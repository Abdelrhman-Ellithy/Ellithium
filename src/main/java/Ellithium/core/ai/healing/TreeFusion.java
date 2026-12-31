package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.crypto.ModelDecryptor;
import Ellithium.core.ai.fusion.FusionDecision;
import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Warm-baseline Tier-2 tree ranker (internal to the healing package): a compact gradient-boosted tree ensemble that RANKS the shortlist as a
 * correction on top of the parametric formula's score:
 * <pre>
 *   rank(c) = parametric(c) + sum of trees(features(c))
 * </pre>
 * Features per candidate are the parametric term row ({@link ParametricFusion#termRow}), pool-relative positions of the cosine, the
 * context-free similarity and the parametric score, and the structural comparison terms ({@link StructuralTerms}); a term one side does not
 * carry is NaN and follows the split's trained missing-value branch. It ranks only for baselines that carry the structural signature
 * ({@link #appliesTo}); any other baseline (stored before the signature existed, or seeded from sparse records) keeps the parametric formula.
 *
 * <p>Forced Top-1 returns the ranked winner. With a real gate, the same baselines are accepted or abstained by a two-head calibrated tree
 * gate over the ranked winner, replacing both the Bayes gate and the small-pool threshold + margin check:
 * <pre>
 *   q          = Platt(q trees(gate row))                                   P(winner is the target | target present)
 *   P(present) = Platt(presence trees(gate row)), prior moved from the training share to the artifact's operating absent prior
 *   accept iff q * P(present) >= c / (1 + c),   c = ai.gate.wrongCost
 * </pre>
 * The gate row is the winner's candidate features plus its ranker margin to the runner-up, its within-pool softmax share and the pool size.
 * The artifact ({@code /Ellithium-fusion/tree_fusion_<version>.json}) is optional: without it every caller keeps the parametric ranking and
 * the Bayes gate.
 *
 * <p>Thread safety: loaded once per model version into one immutable snapshot published through a single volatile field.
 */
final class TreeFusion {
    private TreeFusion() {}

    static final String[] FEATURES;
    static final int N_BASE = 15, PAR = 15, PAR_GAP = 16, Z_COS = 17, Z_S1 = 18, COS_GAP = 19, S1_GAP = 20, LOG_N = 21, STRUCT0 = 22;
    static final int N_FEATURES = STRUCT0 + StructuralTerms.N;
    static {
        String[] base = {"cos", "s1", "alpha", "raw", "pen", "contra", "opp_lm", "lm", "tag", "cons", "rare", "tie", "dup_m", "dup_x", "slot",
                "par", "par_gap", "z_cos", "z_s1", "cos_gap", "s1_gap", "log_n"};
        FEATURES = new String[N_FEATURES];
        System.arraycopy(base, 0, FEATURES, 0, base.length);
        System.arraycopy(StructuralTerms.NAMES, 0, FEATURES, STRUCT0, StructuralTerms.N);
    }

    /** One regression tree in flat arrays; node i is a leaf when feature[i] < 0. missing: 0 = None (NaN read as 0), 1 = Zero, 2 = NaN. */
    record Tree(int[] feature, double[] threshold, int[] left, int[] right, double[] value, boolean[] defaultLeft, int[] missing) {
        double eval(double[] x) {
            int i = 0;
            while (feature[i] >= 0) {
                double v = x[feature[i]];
                boolean goLeft;
                if (Double.isNaN(v)) goLeft = missing[i] == 0 ? 0.0 <= threshold[i] : defaultLeft[i];
                else if (missing[i] == 1 && Math.abs(v) <= 1e-35) goLeft = defaultLeft[i];
                else goLeft = v <= threshold[i];
                i = goLeft ? left[i] : right[i];
            }
            return value[i];
        }
    }

    record Ensemble(Tree[] trees, double base) {
        double eval(double[] x) {
            double s = base;
            for (Tree t : trees) s += t.eval(x);
            return s;
        }
    }

    /** Gate row layout: the winner's candidate features, then ranker margin to the runner-up, winner softmax share, pool size. */
    static final int G_MARGIN = N_FEATURES, G_P = N_FEATURES + 1, G_N = N_FEATURES + 2, N_GATE = N_FEATURES + 3;

    /** Platt-calibrated tree head: probability = sigmoid(a * raw + b). */
    record Head(Ensemble model, double a, double b) {
        double raw(double[] g) { return model.eval(g); }
        double prob(double[] g) { return sigmoid(a * raw(g) + b); }
    }

    private record Loaded(String version, Ensemble ranker, Head q, Head present, double pi0, double operatingPrior, int minPool, String error) {}

    private static volatile Loaded cache;

    static synchronized void reset() { cache = null; }

    private static Loaded snapshot() {
        String version = AIConfigLoader.getModelVersion();
        Loaded l = cache;
        if (l == null || !l.version().equals(version)) l = load(version);
        return l;
    }

    /** True when the artifact for the configured model version is loaded and the parametric fusion (its base score) is active. */
    static boolean available() {
        return snapshot().ranker() != null && ParametricFusion.activeRanking();
    }

    /**
     * Applicability domain: the ranker was trained on baselines that carry the structural signature, so it ranks only for those. A baseline
     * without it (stored before the signature existed, or seeded from sparse records) keeps the parametric formula on every path.
     */
    static boolean appliesTo(ElementFingerprint baseline) {
        if (baseline == null || !available()) return false;
        Map<String, Object> s = StructuralTerms.baselineStruct(baseline);
        return s != null && !s.isEmpty();
    }

    static String lastError() {
        Loaded l = cache;
        return l == null ? null : l.error();
    }

    private static synchronized Loaded load(String version) {
        Loaded l = cache;
        if (l != null && l.version().equals(version)) return l;
        Ensemble ranker = null;
        Head q = null, present = null;
        double pi0 = Double.NaN, opPrior = Double.NaN;
        int minPool = Integer.MAX_VALUE;
        String error = null;
        try {
            byte[] json = ModelDecryptor.decryptResource("/Ellithium-fusion/tree_fusion_" + version + ".json.enc");
            JsonObject o = JsonParser.parseString(new String(json, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"tree-fusion".equals(o.get("type").getAsString()) || !version.equals(o.get("model_version").getAsString()))
                throw new IllegalStateException("artifact is not a tree fusion model for " + version);
            JsonArray names = o.getAsJsonArray("features");
            if (names.size() != N_FEATURES) throw new IllegalStateException("expected " + N_FEATURES + " features, got " + names.size());
            for (int i = 0; i < N_FEATURES; i++)
                if (!FEATURES[i].equals(names.get(i).getAsString())) throw new IllegalStateException("feature " + i + " is " + names.get(i) + ", expected " + FEATURES[i]);
            if (o.getAsJsonArray("gate_features").size() != N_GATE) throw new IllegalStateException("expected " + N_GATE + " gate features");
            Ensemble r = ensemble(o.getAsJsonObject("ranker"), N_FEATURES);
            Head hq = head(o.getAsJsonObject("gate_q")), hp = head(o.getAsJsonObject("gate_present"));
            double p0 = o.get("train_absent_share").getAsDouble(), op = o.get("operating_absent_prior").getAsDouble();
            int mp = o.get("min_pool").getAsInt();
            if (!(p0 > 0 && p0 < 1)) throw new IllegalStateException("train_absent_share must be in (0, 1)");
            if (!(op > 0 && op < 1)) throw new IllegalStateException("operating_absent_prior must be in (0, 1)");
            if (mp < 2) throw new IllegalStateException("min_pool must be >= 2");
            ranker = r; q = hq; present = hp; pi0 = p0; opPrior = op; minPool = mp;
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            System.err.println("[fusion] tree ranking DISABLED, keeping the parametric formula: " + error);
        }
        l = new Loaded(version, ranker, q, present, pi0, opPrior, minPool, error);
        cache = l;
        return l;
    }

    private static Head head(JsonObject o) {
        double a = o.get("platt_a").getAsDouble(), b = o.get("platt_b").getAsDouble();
        if (!(a > 0) || !Double.isFinite(a) || !Double.isFinite(b)) throw new IllegalStateException("gate calibration must be increasing and finite");
        return new Head(ensemble(o, N_GATE), a, b);
    }

    static Ensemble ensemble(JsonObject o, int nFeatures) {
        JsonArray ts = o.getAsJsonArray("trees");
        Tree[] trees = new Tree[ts.size()];
        for (int k = 0; k < trees.length; k++) {
            JsonObject t = ts.get(k).getAsJsonObject();
            int[] f = ints(t, "f"), l = ints(t, "l"), r = ints(t, "r"), mi = ints(t, "m"), d = ints(t, "d");
            double[] th = doubles(t, "t"), v = doubles(t, "v");
            int n = f.length;
            if (n == 0 || th.length != n || v.length != n || mi.length != n || l.length != n || r.length != n || d.length != n)
                throw new IllegalStateException("tree " + k + " arrays are empty or differ in length");
            boolean[] dl = new boolean[n];
            for (int i = 0; i < n; i++) {
                dl[i] = d[i] != 0;
                if (f[i] >= nFeatures) throw new IllegalStateException("tree " + k + " node " + i + " reads feature " + f[i]);
                if (f[i] >= 0 && (l[i] <= i || r[i] <= i || l[i] >= n || r[i] >= n))
                    throw new IllegalStateException("tree " + k + " node " + i + " has invalid children");
                if (mi[i] < 0 || mi[i] > 2) throw new IllegalStateException("tree " + k + " node " + i + " has unknown missing type " + mi[i]);
            }
            trees[k] = new Tree(f, th, l, r, v, dl, mi);
        }
        double base = o.has("base") ? o.get("base").getAsDouble() : 0.0;
        if (!Double.isFinite(base)) throw new IllegalStateException("ranker base is not finite");
        return new Ensemble(trees, base);
    }

    private static int[] ints(JsonObject t, String k) {
        JsonArray a = t.getAsJsonArray(k);
        int[] out = new int[a.size()];
        for (int i = 0; i < out.length; i++) out[i] = a.get(i).getAsInt();
        return out;
    }

    private static double[] doubles(JsonObject t, String k) {
        JsonArray a = t.getAsJsonArray(k);
        double[] out = new double[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsDouble();
            if (!Double.isFinite(out[i])) throw new IllegalStateException(k + "[" + i + "] is not finite");
        }
        return out;
    }

    // ───────────────────────────── features ─────────────────────────────

    /** Candidate feature rows for one shortlist (same order as {@code attrs}). */
    static double[][] features(ElementFingerprint baseline, List<Map<String, Object>> attrs, double[] cos) {
        int n = attrs.size();
        double[][] terms = new double[n][];
        for (int i = 0; i < n; i++) terms[i] = ParametricFusion.termRow(baseline, attrs.get(i) == null ? Map.of() : attrs.get(i), cos[i]);
        double[] w = ParametricFusion.weights();
        double[] par = w == null ? new double[n] : ParametricFusion.scores(terms, w);
        double maxPar = Double.NEGATIVE_INFINITY, maxCos = Double.NEGATIVE_INFINITY, maxS1 = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            maxPar = Math.max(maxPar, par[i]);
            maxCos = Math.max(maxCos, terms[i][ParametricFusion.COS]);
            maxS1 = Math.max(maxS1, terms[i][ParametricFusion.S1]);
        }
        double[] zc = z(terms, ParametricFusion.COS), zs = z(terms, ParametricFusion.S1);
        double[][] out = new double[n][N_FEATURES];
        for (int i = 0; i < n; i++) {
            double[] x = out[i];
            System.arraycopy(terms[i], 0, x, 0, N_BASE);
            x[PAR] = par[i];
            x[PAR_GAP] = par[i] - maxPar;
            x[Z_COS] = zc[i];
            x[Z_S1] = zs[i];
            x[COS_GAP] = terms[i][ParametricFusion.COS] - maxCos;
            x[S1_GAP] = terms[i][ParametricFusion.S1] - maxS1;
            x[LOG_N] = Math.log(n);
            double[] st = StructuralTerms.row(baseline, attrs.get(i) == null ? Map.of() : attrs.get(i));
            System.arraycopy(st, 0, x, STRUCT0, StructuralTerms.N);
        }
        return out;
    }

    private static double[] z(double[][] rows, int col) {
        int n = rows.length;
        double m = 0;
        for (double[] r : rows) m += r[col];
        m /= n;
        double v = 0;
        for (double[] r : rows) v += (r[col] - m) * (r[col] - m);
        double sd = Math.sqrt(v / n) + 1e-6;
        double[] out = new double[n];
        for (int i = 0; i < n; i++) out[i] = (rows[i][col] - m) / sd;
        return out;
    }

    /** Ranker score of one feature row: the parametric score plus the trees' correction. */
    static double score(Ensemble ranker, double[] x) {
        return x[PAR] + ranker.eval(x);
    }

    /**
     * Ranks a fusion pool; null when the ranker is unavailable or the pool is empty. The result carries the winner index, its within-pool
     * softmax share and the runner-up's (no abstention: callers keep their own gate).
     */
    static FusionDecision.Result decide(ElementFingerprint baseline, List<FusionDecision.Cand> pool) {
        Ensemble ranker = snapshot().ranker();
        if (ranker == null || pool == null || pool.isEmpty() || !appliesTo(baseline)) return null;
        List<Map<String, Object>> attrs = new ArrayList<>(pool.size());
        double[] cos = new double[pool.size()];
        for (int i = 0; i < cos.length; i++) {
            attrs.add(pool.get(i).attrs() == null ? Map.of() : pool.get(i).attrs());
            cos[i] = pool.get(i).cosine();
        }
        double[][] x = features(baseline, attrs, cos);
        double[] s = new double[x.length];
        int top = 0;
        for (int i = 0; i < x.length; i++) {
            s[i] = score(ranker, x[i]);
            if (s[i] > s[top]) top = i;
        }
        double z = 0, second = 0;
        for (double v : s) z += Math.exp(v - s[top]);
        for (int i = 0; i < s.length; i++) if (i != top) second = Math.max(second, Math.exp(s[i] - s[top]) / z);
        return new FusionDecision.Result(top, 1.0 / z, second, true, s);
    }

    // ───────────────────────────── gate ─────────────────────────────

    /** Gate row for the winner {@code top} of ranker scores {@code s}. */
    static double[] gateRow(double[][] x, double[] s, int top) {
        double[] g = new double[N_GATE];
        System.arraycopy(x[top], 0, g, 0, N_FEATURES);
        double second = Double.NEGATIVE_INFINITY, z = 0;
        for (int i = 0; i < s.length; i++) {
            if (i != top) second = Math.max(second, s[i]);
            z += Math.exp(s[i] - s[top]);
        }
        g[G_MARGIN] = s.length > 1 ? s[top] - second : Double.NaN;
        g[G_P] = 1.0 / z;
        g[G_N] = s.length;
        return g;
    }

    /** P_valid of a gate row at absent prior {@code pi}: q times the prior-moved presence probability (pi <= 0: q alone). */
    static double posterior(double[] g, double pi) {
        Loaded l = snapshot();
        if (l.q() == null) return Double.NaN;
        double q = l.q().prob(g);
        if (pi <= 0.0) return q;
        double pr = Math.min(1 - 1e-12, Math.max(1e-12, l.present().prob(g)));
        double logit = Math.log(pr / (1 - pr)) - Math.log((1 - l.pi0()) / l.pi0()) + Math.log((1 - pi) / pi);
        return q * sigmoid(logit);
    }

    /** Gated decision: the ranked winner and its posterior at the gate's operating absent prior. */
    record Gated(int index, double pValid, double[] scores) {}

    /** Ranks the pool and scores the winner with the tree gate; null outside its domain (baseline without the signature, or a pool smaller than
     * the gate's minimum pool: the small-pool check keeps deciding there). */
    static Gated gated(ElementFingerprint baseline, List<FusionDecision.Cand> pool) {
        Loaded l = snapshot();
        if (l.ranker() == null || l.q() == null || pool == null || pool.size() < l.minPool() || !appliesTo(baseline)) return null;
        List<Map<String, Object>> attrs = new ArrayList<>(pool.size());
        double[] cos = new double[pool.size()];
        for (int i = 0; i < cos.length; i++) {
            attrs.add(pool.get(i).attrs() == null ? Map.of() : pool.get(i).attrs());
            cos[i] = pool.get(i).cosine();
        }
        double[][] x = features(baseline, attrs, cos);
        double[] s = new double[x.length];
        int top = 0;
        for (int i = 0; i < x.length; i++) {
            s[i] = score(l.ranker(), x[i]);
            if (s[i] > s[top]) top = i;
        }
        return new Gated(top, posterior(gateRow(x, s, top), l.operatingPrior()), s);
    }

    static Head gateHead(boolean presence) { Loaded l = snapshot(); return presence ? l.present() : l.q(); }

    /** The gate's operating absent prior (a Neyman-Pearson operating point stored with the model) and its applicability domain. */
    static double operatingPrior() { return snapshot().operatingPrior(); }

    static int minPool() { return snapshot().minPool(); }

    private static double sigmoid(double z) { return 1.0 / (1.0 + Math.exp(-z)); }
}

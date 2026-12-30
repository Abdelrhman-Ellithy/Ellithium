package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.fusion.FusionDecision;
import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Default Tier-2 fusion ({@code ai.fusion.mode=parametric}): a compact, sign-constrained parametric fusion formula
 * fitted on a training corpus of real-DOM pools (listwise ranking objective) over the SAME per-candidate terms the linear scorer computes
 * ({@link EnsembleHealer#fusionTerms}): pool-z-scored cosine and context-free s1 with separate weights for labelled and unlabelled baselines,
 * contradiction and opposing-landmark penalties, landmark / same-tag / consensus / rare-class / tie-context bonuses, duplicate-ordinal
 * match (+) / mismatch (-) when both sides know their duplicate count and ordinal, pixel-free slot identity (+, ranking only). f2 is not used (it needs a
 * broken locator, which the corpus does not have).
 *
 * <p>Ranking only: it picks the winner when the caller asked for no abstention (threshold 0 and margin 0, forced Top-1); with a real gate the
 * linear scorer keeps deciding accept / abstain (its absolute scale is the calibrated one), and this formula may only choose another
 * candidate that clears the same absolute floor.
 *
 * <p>Thread safety: the artifact is loaded once per model version into one immutable {@link Loaded} snapshot published through a single
 * volatile field, so concurrent callers see either no snapshot or a complete one.
 */
public final class ParametricFusion {
    private ParametricFusion() {}

    static final int COS = 0, S1 = 1, ALPHA = 2, RAW = 3, PEN = 4, CONTRA = 5, OPPLM = 6, LM = 7, TAG = 8, CONS = 9, RARE = 10, TIE = 11, DUPM = 12, DUPX = 13, SLOT = 14, ROW = 15;
    static final int N_WEIGHTS = 14;

    /** One complete load attempt for a model version: weights == null means the formula is disabled for that version (error says why). */
    private record Loaded(String version, double[] weights, String error) {}

    private static volatile Loaded cache;

    public static boolean activeForcedRanking() {
        return "parametric".equals(AIConfigLoader.getFusionMode()) && AIConfigLoader.getOnnxSimilarityThreshold() <= 0.0
                && AIConfigLoader.getAmbiguityMargin() <= 0.0 && weights() != null;
    }

    /** Ranking is parametric (any gate); abstention stays with the calibrated linear gate. */
    public static boolean activeRanking() {
        return "parametric".equals(AIConfigLoader.getFusionMode()) && weights() != null;
    }

    public static String lastError() {
        Loaded l = cache;
        return l == null ? null : l.error();
    }

    static synchronized void reset() { cache = null; }

    static double[] weights() {
        String version = AIConfigLoader.getModelVersion();
        Loaded l = cache;
        if (l == null || !l.version().equals(version)) l = load(version);
        return l.weights();
    }

    /** Loads (or returns the already published) snapshot for {@code version}; the snapshot is complete before it becomes visible. */
    private static synchronized Loaded load(String version) {
        Loaded l = cache;
        if (l != null && l.version().equals(version)) return l;
        double[] w = null;
        String error = null;
        try (InputStream in = ParametricFusion.class.getResourceAsStream("/Ellithium-fusion/fusion_parametric_" + version + ".json")) {
            if (in == null) throw new IllegalStateException("no parametric fusion artifact for model version " + version);
            JsonObject o = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!o.has("type") || !o.has("model_version") || !o.has("weights"))
                throw new IllegalStateException("artifact is missing type / model_version / weights");
            if (!"parametric".equals(o.get("type").getAsString()) || !version.equals(o.get("model_version").getAsString()))
                throw new IllegalStateException("artifact is not a parametric formula for " + version);
            JsonArray a = o.getAsJsonArray("weights");
            if (a.size() != N_WEIGHTS) throw new IllegalStateException("expected " + N_WEIGHTS + " weights, got " + a.size() + " (stale artifact?)");
            double[] parsed = new double[a.size()];
            for (int i = 0; i < parsed.length; i++) {
                parsed[i] = a.get(i).getAsDouble();
                if (!Double.isFinite(parsed[i])) throw new IllegalStateException("weight " + i + " is not finite");
            }
            w = parsed;
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            System.err.println("[fusion] ai.fusion.mode=parametric DISABLED, falling back to linear: " + error);
        }
        l = new Loaded(version, w, error);
        cache = l;
        return l;
    }

    /** One term row per candidate, exactly as the offline term dump emits it. */
    static double[] termRow(ElementFingerprint b, Map<String, Object> attrs, double cos) {
        double s1;
        try { s1 = b.scoreSimilarityDetailed(attrs, null).clampedScore(); } catch (Exception e) { s1 = 0.0; }
        boolean hasLabel = !blank(b.getText()) || !blank(b.getAriaLabel()) || !blank(b.getPlaceholder()) || !blank(b.getTitle())
                || !blank(b.getAlt()) || !blank(b.getLabel());
        double a = hasLabel ? 0.35 : 0.50;
        EnsembleHealer.FusionTerms t = EnsembleHealer.fusionTerms(b, attrs, cos, s1, Double.NaN, a, false, true, () -> false);
        double raw = (1 - a) * cos + a * s1;
        // duplicate ordinal: decided only when BOTH sides know their duplicate count/ordinal; unknown is neither match nor mismatch
        boolean dupKnown = b.getDupCount() >= 2 && b.getDupOrdinal() >= 0
                && attrs.get("dup-count") instanceof Number && attrs.get("dup-ordinal") instanceof Number;
        boolean dupMatch = dupKnown && b.dupOrdinalMatches(attrs);
        return new double[]{cos, s1, a, raw, t.baseFused() - raw, (t.contradicted() || t.opposingForm()) ? 1 : 0,
                (!t.contradicted() && !t.opposingForm() && t.opposingLandmark()) ? 1 : 0, t.landmarkBonus(), t.softTagBonus(), t.consensusBonus(),
                t.rareBonus(), t.tieCtxBonus(), dupMatch ? 1 : 0, (dupKnown && !dupMatch) ? 1 : 0, slotMatch(b, attrs) ? 1 : 0};
    }

    /**
     * Pixel-free slot identity: same tag, same parent tag, same index among the parent's element children and the same previous / next sibling
     * tags (DOM order only, no coordinates, so reflow-invariant). Requires a KNOWN baseline parent tag and child index: baselines without slot
     * capture (legacy, CSV-seeded) never match. Used ONLY to rank inside the pool; accept / abstain stays with the absolute linear gate,
     * because a deleted element's slot is often taken by a neighbour.
     */
    static boolean slotMatch(ElementFingerprint b, Map<String, Object> a) {
        if (blank(b.getParentTag()) || b.getChildIndex() < 0 || blank(b.getTagName())) return false;
        if (!(a.get("child-index") instanceof Number ci) || ci.intValue() != b.getChildIndex()) return false;
        return b.getTagName().equalsIgnoreCase(String.valueOf(a.get("tag")))
                && b.getParentTag().equalsIgnoreCase(String.valueOf(a.get("parent-tag")))
                && sameTag(b.getPrevSiblingTag(), a.get("prev-sib")) && sameTag(b.getNextSiblingTag(), a.get("next-sib"));
    }

    private static boolean sameTag(String x, Object y) {
        String a = blank(x) ? "" : x.trim().toLowerCase(java.util.Locale.ROOT);
        String c = (y == null || String.valueOf(y).isBlank()) ? "" : String.valueOf(y).trim().toLowerCase(java.util.Locale.ROOT);
        return a.equals(c);
    }

    /** The formula over a pool of term rows (pool-relative z-scores of cos and s1). */
    static double[] scores(double[][] rows, double[] w) {
        int n = rows.length;
        double[] zc = z(rows, COS), zs = z(rows, S1), out = new double[n];
        for (int i = 0; i < n; i++) {
            double[] r = rows[i];
            double lab = r[ALPHA] < 0.4 ? 1.0 : 0.0;
            double[] f = {zc[i] * lab, zs[i] * lab, zc[i] * (1 - lab), zs[i] * (1 - lab), r[CONTRA], r[OPPLM],
                    r[LM] > 0 ? 1 : 0, r[TAG] > 0 ? 1 : 0, r[CONS] > 0 ? 1 : 0, r[RARE] / 0.06, r[TIE] / 0.06, r[DUPM], r[DUPX], r[SLOT]};
            double s = 0;
            for (int k = 0; k < f.length; k++) s += w[k] * f[k];
            out[i] = s;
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

    /** Forced-ranking decision in the shape the scorers already consume; null when inactive. */
    public static FusionDecision.Result decide(ElementFingerprint baseline, List<FusionDecision.Cand> pool) {
        double[] w = weights();
        if (w == null || baseline == null || pool == null || pool.isEmpty()) return null;
        double[][] rows = new double[pool.size()][];
        for (int i = 0; i < rows.length; i++) rows[i] = termRow(baseline, pool.get(i).attrs() == null ? Map.of() : pool.get(i).attrs(), pool.get(i).cosine());
        double[] s = scores(rows, w);
        int top = 0;
        for (int i = 1; i < s.length; i++) if (s[i] > s[top]) top = i;
        // report within-pool softmax probabilities: the raw score can be negative, and Tier 2 drops outcomes scored below the threshold
        double z = 0;
        for (double v : s) z += Math.exp(v - s[top]);
        double second = 0.0;
        for (int i = 0; i < s.length; i++) if (i != top) second = Math.max(second, Math.exp(s[i] - s[top]) / z);
        return new FusionDecision.Result(top, 1.0 / z, second, true, s);
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}

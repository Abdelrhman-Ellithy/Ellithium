package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Warm-baseline Tier-2 accept rule ({@code ai.gate.mode=bayes}, default). For the linear top candidate of the shortlist the gate reads
 * s = its final fused score and m = its rank margin to the runner-up, and computes the posterior that the returned element is the target:
 * <pre>
 *   P_valid(s, m) = q(s, m) * P(present | s, m; pi)
 *   q            = sigmoid(a0 + a1 * s + a2 * sqrt(m))                      probability the winner is right when the target exists
 *   logit P(present) = b0 + b1 * s + b2 * sqrt(m) - log((1 - pi0) / pi0) + log((1 - pi) / pi)     (= 1 when pi = 0)
 * </pre>
 * Both curves are monotone logistic fits on a training corpus of pools the Tier-1 decisive rule would defer, and {@code pi0} is the absent
 * share of that corpus, so the prior can be moved to the deployment's own {@code pi = ai.gate.absentPrior}. Accept iff
 * {@code P_valid >= c / (1 + c)} with {@code c = ai.gate.wrongCost} (the Bayes decision when a wrong heal costs c correct heals). This single
 * rule replaces the threshold + margin + tie-break rectangle on the warm path only, for shortlist pools inside the fitted support
 * ({@link #minPool()}); cold start, forced Top-1 and smaller pools are never routed here.
 *
 * <p>Thread safety: the artifact is loaded once per model version into one immutable snapshot published through a single volatile field.
 */
public final class BayesGate {
    private BayesGate() {}

    private record Loaded(String version, double[] q, double[] lr, double pi0, int minPool, String error) {}

    private static volatile Loaded cache;

    /**
     * Applicability domain: the curves were fitted on shortlist pools of at least this many candidates; the margin is relative to the
     * runner-up, so smaller pools (and the single-candidate margin convention) keep the threshold + margin gate.
     */
    public static int minPool() { return snapshot().minPool(); }

    /** Active on the warm (baseline) path of a real gate: mode bayes, a loaded artifact, and not forced Top-1 (threshold 0 and margin 0). */
    public static boolean active() {
        if (!"bayes".equals(AIConfigLoader.getGateMode())) return false;
        if (AIConfigLoader.getOnnxSimilarityThreshold() <= 0.0 && AIConfigLoader.getAmbiguityMargin() <= 0.0) return false;
        return snapshot().q() != null;
    }

    public static String lastError() {
        Loaded l = cache;
        return l == null ? null : l.error();
    }

    static synchronized void reset() { cache = null; }

    private static Loaded snapshot() {
        String version = AIConfigLoader.getModelVersion();
        Loaded l = cache;
        if (l == null || !l.version().equals(version)) l = load(version);
        return l;
    }

    private static synchronized Loaded load(String version) {
        Loaded l = cache;
        if (l != null && l.version().equals(version)) return l;
        double[] q = null, lr = null;
        double pi0 = Double.NaN;
        int minPool = Integer.MAX_VALUE;
        String error = null;
        try (InputStream in = BayesGate.class.getResourceAsStream("/Ellithium-fusion/gate_bayes_" + version + ".json")) {
            if (in == null) throw new IllegalStateException("no Bayes gate artifact for model version " + version);
            JsonObject o = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            if (!o.has("type") || !"bayes-gate".equals(o.get("type").getAsString())) throw new IllegalStateException("artifact is not a Bayes gate");
            if (!o.has("model_version") || !version.equals(o.get("model_version").getAsString()))
                throw new IllegalStateException("Bayes gate artifact was fitted for another model version");
            double[] pq = arr(o, "present_correct"), pl = arr(o, "present_vs_absent");
            double p0 = o.get("train_absent_share").getAsDouble();
            if (pq.length != 3 || pl.length != 3) throw new IllegalStateException("Bayes gate expects 3 coefficients per curve");
            for (int i = 1; i < 3; i++)
                if (pq[i] < 0 || pl[i] < 0) throw new IllegalStateException("Bayes gate curves must be monotone (non-negative slopes)");
            if (!(p0 > 0 && p0 < 1)) throw new IllegalStateException("train_absent_share must be in (0, 1)");
            if (!o.has("min_pool") || o.get("min_pool").getAsInt() < 2) throw new IllegalStateException("min_pool must be >= 2");
            q = pq; lr = pl; pi0 = p0; minPool = o.get("min_pool").getAsInt();
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            System.err.println("[gate] ai.gate.mode=bayes DISABLED, keeping the threshold + margin gate: " + error);
        }
        l = new Loaded(version, q, lr, pi0, minPool, error);
        cache = l;
        return l;
    }

    private static double[] arr(JsonObject o, String k) {
        JsonArray a = o.getAsJsonArray(k);
        double[] v = new double[a.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = a.get(i).getAsDouble();
            if (!Double.isFinite(v[i])) throw new IllegalStateException(k + "[" + i + "] is not finite");
        }
        return v;
    }

    private static double sigmoid(double z) { return 1.0 / (1.0 + Math.exp(-z)); }

    /** P_valid(s, m) for an explicit prior; NaN when the artifact is unavailable. */
    static double posterior(double s, double m, double pi) {
        Loaded l = snapshot();
        if (l.q() == null) return Double.NaN;
        double r = Math.sqrt(Math.max(0.0, m));
        double q = sigmoid(l.q()[0] + l.q()[1] * s + l.q()[2] * r);
        if (pi <= 0.0) return q;
        double logitPresent = l.lr()[0] + l.lr()[1] * s + l.lr()[2] * r - Math.log((1 - l.pi0()) / l.pi0()) + Math.log((1 - pi) / pi);
        return q * sigmoid(logitPresent);
    }

    /** P_valid(s, m) at the configured {@code ai.gate.absentPrior}. */
    public static double posterior(double s, double m) { return posterior(s, m, AIConfigLoader.getGateAbsentPrior()); }

    /** The accept cut c / (1 + c) at the configured {@code ai.gate.wrongCost}. */
    public static double acceptCut() {
        double c = AIConfigLoader.getGateWrongCost();
        return c / (1.0 + c);
    }

    /**
     * Heal score reported downstream: the posterior mapped monotonically onto the configured threshold scale, so the accept cut reports exactly
     * {@code ai.onnx.similarityThreshold} and a certain heal reports 1 (downstream checks compare heal scores against that threshold).
     */
    public static double reportedScore(double posterior, double cut, double configuredThreshold) {
        double thr = Math.max(0.0, Math.min(1.0, configuredThreshold));
        double r = posterior >= cut ? thr + (1.0 - thr) * (posterior - cut) / (1.0 - cut) : thr * posterior / cut;
        return Math.max(0.0, Math.min(1.0, r));
    }
}

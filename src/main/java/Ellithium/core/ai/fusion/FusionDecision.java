package Ellithium.core.ai.fusion;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The ONE decision step shared by every Tier-2 path (shortlist scorer, full-scan scorer, mutation-derived candidates) when a learned ranker is active:
 * extract the {@link FusionFeatures} over the whole candidate pool, score it, and apply the calibrated abstention gate
 * (accept the top candidate only if {@code p_top >= tau} AND {@code p_top - p_second >= delta_p}). Pure and deterministic: no driver, no I/O.
 *
 * <p>{@code s1} is recomputed here from the baseline exactly as at training time (no structural context), so the serve-time feature equals the
 * trained feature even though the legacy paths carry a context-weighted Tier-1 score.
 */
public final class FusionDecision {
    private FusionDecision() {}

    public record Cand(int poolIdx, Map<String, Object> attrs, double cosine) {}

    /** @param index index into the input list of the top candidate; @param accepted whether it passes the calibrated gate. */
    public record Result(int index, double p, double pSecond, boolean accepted, double[] scores) {}

    /** @return null when no ranker is active or the pool cannot be scored (the caller then keeps the linear path). */
    public static Result decide(ElementFingerprint baseline, List<Cand> pool) {
        FusionRuntime.Loaded l = FusionRuntime.get();
        if (l == null || baseline == null || pool == null || pool.isEmpty()) return null;
        return decide(l.ranker(), l.gate(), baseline, pool);
    }

    /** Explicit-ranker overload (unit tests, offline evaluation). */
    public static Result decide(FusionRanker ranker, FusionRanker.Gate gate, ElementFingerprint baseline, List<Cand> pool) {
        List<FusionFeatureExtractor.Candidate> cands = new ArrayList<>(pool.size());
        for (Cand c : pool) cands.add(new FusionFeatureExtractor.Candidate(c.attrs() == null ? Map.of() : c.attrs(), c.cosine(), s1(baseline, c.attrs())));
        double[][] raw = FusionFeatureExtractor.extract(baseline, cands);
        double[] p = ranker.score(raw);
        int top = 0;
        for (int i = 1; i < p.length; i++) if (p[i] > p[top]) top = i;
        double second = 0.0;
        for (int i = 0; i < p.length; i++) if (i != top && p[i] > second) second = p[i];
        // A caller that configured threshold = 0 AND margin = 0 asked for NO abstention (forced Top-1 evaluation): the ranker then only ranks.
        boolean forced = AIConfigLoader.getOnnxSimilarityThreshold() <= 0.0 && AIConfigLoader.getAmbiguityMargin() <= 0.0;
        boolean accept = forced || (p[top] >= gate.tau() && (p[top] - second) >= gate.deltaP());
        if (Boolean.getBoolean("ai.fusion.trace")) {
            StringBuilder fv = new StringBuilder();
            for (double v : raw[top]) fv.append(Double.isNaN(v) ? "nan" : String.format(java.util.Locale.ROOT, "%.4f", v)).append(',');
            System.err.printf("[FUSION-TRACE] kind=%s n=%d p_top=%.4f p_second=%.4f tau=%.3f delta=%.3f forced=%s accepted=%s F=[%s]%n",
                    ranker.kind(), p.length, p[top], second, gate.tau(), gate.deltaP(), forced, accept, fv);
        }
        return new Result(top, p[top], second, accept, p);
    }

    private static double s1(ElementFingerprint baseline, Map<String, Object> attrs) {
        if (attrs == null) return 0.0;
        try {
            return baseline.scoreSimilarityDetailed(attrs, null).clampedScore();
        } catch (Exception e) {
            return 0.0;
        }
    }
}

package Ellithium.core.ai.fusion;

import Ellithium.core.ai.config.AIConfigLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Process-wide switch for the learned ranker. {@code -Dai.fusion.mode=linear} (default) leaves the hand-tuned fusion completely untouched:
 * {@link #active()} is false and no fusion code runs. {@code lgbm} / {@code logistic} load the matching artifact from the classpath
 * ({@code /Ellithium-fusion/}). Any load failure (missing file, feature-hash mismatch, malformed JSON) disables the ranker and keeps the
 * linear path -- loudly, once -- so a stale model can never be scored silently. These are research modes: the library ships no ranker
 * artifact, so they take effect only when one is supplied on the classpath.
 */
public final class FusionRuntime {
    private FusionRuntime() {}

    public record Loaded(String mode, FusionRanker ranker, FusionRanker.Gate gate) {}

    private static volatile Loaded loaded;
    private static volatile String loadedFor;
    private static volatile String lastError;

    public static boolean active() { return get() != null; }

    public static String lastError() { return lastError; }

    /** Test hook / config change: drop the cached artifact so the next call re-reads {@code ai.fusion.mode}. */
    public static synchronized void reset() { loaded = null; loadedFor = null; lastError = null; }

    public static Loaded get() {
        String mode = AIConfigLoader.getFusionMode();
        if (!"lgbm".equals(mode) && !"logistic".equals(mode)) return null;     // linear, or the parametric formula (not a FusionRanker)
        // A ranker is bound to the cosine distribution of the embedding model it was trained on: v3 loads ONLY the *_v3 artifacts (never a v2-trained one).
        String version = AIConfigLoader.getModelVersion();
        String key = mode + "|" + version;
        Loaded l = loaded;
        if (l != null && key.equals(loadedFor)) return l;
        synchronized (FusionRuntime.class) {
            if (loaded != null && key.equals(loadedFor)) return loaded;
            if (key.equals(loadedFor)) return null;             // already failed for this mode: do not retry or re-log on every heal
            loadedFor = key;
            lastError = null;
            String stem = ("lgbm".equals(mode) ? "gbdt" : "logistic") + ("v3".equals(version) ? "_v3" : "");
            try {
                FusionRanker ranker = FusionRanker.parse(read("/Ellithium-fusion/fusion_ranker_" + stem + ".json"), "fusion_ranker_" + stem + ".json");
                FusionRanker.Gate gate = FusionRanker.parseGate(read("/Ellithium-fusion/fusion_calibration_" + stem + ".json"), "fusion_calibration_" + stem + ".json");
                loaded = new Loaded(mode, ranker, gate);
            } catch (Exception e) {
                loaded = null;
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                System.err.println("[fusion] ai.fusion.mode=" + mode + " DISABLED, falling back to linear: " + lastError);
            }
            return loaded;
        }
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = FusionRuntime.class.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("missing classpath resource " + resource);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

package Ellithium.core.ai.fusion;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A learned, monotone candidate ranker over {@link FusionFeatures}. Implementations are pure Java (no native or ONNX dependency), deterministic
 * and microsecond-fast, and are only ever created through {@link #load}, which REFUSES an artifact whose feature hash differs from
 * {@link FusionFeatures#HASH}.
 */
public interface FusionRanker {

    /** Probability in [0,1] that each candidate is the intended element; input = {@link FusionFeatureExtractor#extract} rows. */
    double[] score(double[][] rawFeatures);

    String kind();

    /** Calibrated abstention gate: accept the top candidate only if p >= tau AND (p_top - p_second) >= deltaP. */
    record Gate(double tau, double deltaP) {}

    static double sigmoid(double z) {
        return 1.0 / (1.0 + Math.exp(-Math.max(-30.0, Math.min(30.0, z))));
    }

    /** Loads {@code fusion_ranker_<kind>.json}; throws on a feature-hash mismatch so a stale model can never be scored silently. */
    static FusionRanker load(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8), file.getFileName().toString());
    }

    /** Same as {@link #load} for JSON already in memory (classpath resources); {@code name} is only used in error messages. */
    static FusionRanker parse(String json, String name) {
        JsonObject o = new Gson().fromJson(json, JsonObject.class);
        String hash = o.has("feature_hash") ? o.get("feature_hash").getAsString() : "";
        if (!FusionFeatures.HASH.equals(hash)) {
            throw new IllegalStateException("fusion ranker " + name + " was trained for feature set '" + hash
                    + "' but this build extracts '" + FusionFeatures.HASH + "' -- refusing to score");
        }
        String type = o.get("type").getAsString();
        return switch (type) {
            case "logistic" -> LogisticRanker.from(o);
            case "gbdt" -> TreeEnsembleRanker.from(o);
            default -> throw new IllegalStateException("unknown fusion ranker type: " + type);
        };
    }

    /** Loads the calibrated gate ({@code fusion_calibration.json}); same feature-hash refusal as {@link #load}. */
    static Gate loadGate(Path file) throws IOException {
        return parseGate(Files.readString(file, StandardCharsets.UTF_8), file.getFileName().toString());
    }

    static Gate parseGate(String json, String name) {
        JsonObject o = new Gson().fromJson(json, JsonObject.class);
        if (!FusionFeatures.HASH.equals(o.has("feature_hash") ? o.get("feature_hash").getAsString() : "")) {
            throw new IllegalStateException("fusion calibration " + name + " does not match the extractor's feature hash");
        }
        return new Gate(o.get("tau").getAsDouble(), o.get("delta_p").getAsDouble());
    }

    // ------------------------------------------------------------------------------------------------ implementations

    /** Standardise -> sign-constrained linear -> sigmoid. */
    final class LogisticRanker implements FusionRanker {
        private final double[] mean, std, coef;
        private final double intercept;

        private LogisticRanker(double[] mean, double[] std, double[] coef, double intercept) {
            this.mean = mean; this.std = std; this.coef = coef; this.intercept = intercept;
        }

        static LogisticRanker from(JsonObject o) {
            double[] mean = arr(o.getAsJsonArray("mean")), std = arr(o.getAsJsonArray("std")), coef = arr(o.getAsJsonArray("coef"));
            if (mean.length != FusionFeatures.N_MODEL || std.length != mean.length || coef.length != mean.length) {
                throw new IllegalStateException("logistic ranker width " + mean.length + " != " + FusionFeatures.N_MODEL);
            }
            return new LogisticRanker(mean, std, coef, o.get("intercept").getAsDouble());
        }

        @Override public double[] score(double[][] raw) {
            double[] p = new double[raw.length];
            for (int i = 0; i < raw.length; i++) {
                double[] x = FusionFeatures.toModelInput(raw[i]);
                double z = intercept;
                for (int j = 0; j < x.length; j++) z += coef[j] * (x[j] - mean[j]) / std[j];
                p[i] = sigmoid(z);
            }
            return p;
        }

        @Override public String kind() { return "logistic"; }
    }

    /** Gradient-boosted trees (LightGBM dump): sum of leaf values -> sigmoid. Split rule {@code x[f] <= threshold -> left}. */
    final class TreeEnsembleRanker implements FusionRanker {
        private final int[][] feature, left, right;      // per tree, per node; a negative child c encodes leaf index (-c - 1)
        private final double[][] threshold, leaf;

        private TreeEnsembleRanker(int[][] f, double[][] t, int[][] l, int[][] r, double[][] lv) {
            this.feature = f; this.threshold = t; this.left = l; this.right = r; this.leaf = lv;
        }

        static TreeEnsembleRanker from(JsonObject o) {
            JsonArray trees = o.getAsJsonArray("trees");
            int n = trees.size();
            int[][] f = new int[n][], l = new int[n][], r = new int[n][];
            double[][] t = new double[n][], lv = new double[n][];
            for (int k = 0; k < n; k++) {
                JsonObject tr = trees.get(k).getAsJsonObject();
                f[k] = iarr(tr.getAsJsonArray("feature")); l[k] = iarr(tr.getAsJsonArray("left")); r[k] = iarr(tr.getAsJsonArray("right"));
                t[k] = arr(tr.getAsJsonArray("threshold")); lv[k] = arr(tr.getAsJsonArray("leaf"));
                for (int fi : f[k]) if (fi >= FusionFeatures.N_MODEL) throw new IllegalStateException("tree references feature " + fi);
            }
            return new TreeEnsembleRanker(f, t, l, r, lv);
        }

        @Override public double[] score(double[][] raw) {
            double[] p = new double[raw.length];
            for (int i = 0; i < raw.length; i++) {
                double[] x = FusionFeatures.toModelInput(raw[i]);
                double z = 0;
                for (int k = 0; k < feature.length; k++) {
                    int node = 0;
                    while (true) {
                        int next = x[feature[k][node]] <= threshold[k][node] ? left[k][node] : right[k][node];
                        if (next < 0) { z += leaf[k][-next - 1]; break; }
                        node = next;
                    }
                }
                p[i] = sigmoid(z);
            }
            return p;
        }

        @Override public String kind() { return "gbdt"; }
    }

    private static double[] arr(JsonArray a) {
        double[] d = new double[a.size()];
        int i = 0;
        for (JsonElement e : a) d[i++] = e.getAsDouble();
        return d;
    }

    private static int[] iarr(JsonArray a) {
        int[] d = new int[a.size()];
        int i = 0;
        for (JsonElement e : a) d[i++] = e.getAsInt();
        return d;
    }
}

package Ellithium.core.ai.fusion;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The contract between {@link FusionFeatureExtractor} (Java, the ONLY implementation of the features) and any trained ranker
 * ({@link FusionRanker}). A ranker artifact carries the {@link #HASH} it was trained against; a mismatching artifact is refused,
 * so a changed feature definition can never be silently scored by a stale model.
 *
 * <p>26 base features (reflow-invariant: no pixel, index or bounding-box inputs) plus one missing-value flag per nullable feature.
 * A feature whose inputs are absent on either side is {@code NaN} (unknown), never 0: 0 means "known and mismatching", and a monotone
 * ranker would punish an absent baseline field as a contradiction. {@link #toModelInput} imputes NaN to 0 and appends the flags.
 *
 * <p>Version 2 adds channel-reliability features so a ranker can tell, on any page, whether the semantic channel ({@code cos}) or the
 * identity/structure channel ({@code s1}) is the decisive one: symmetric gap/margin/z for both channels, a both-channels-agree flag,
 * label-presence flags on both sides and an exact stable-identity flag.
 */
public final class FusionFeatures {
    private FusionFeatures() {}

    /** Bump when any feature's definition changes. */
    public static final String VERSION = "fusion-features-2";

    public static final String[] BASE = {
            "cos", "cos_gap_best", "cos_margin_other", "cos_z",                 // 0-3   semantic channel, pool-relative
            "s1", "s1_gap_best", "s1_margin_other", "s1_z",                     // 4-7   identity/structure channel, pool-relative
            "both_top",                                                         // 8     candidate is #1 on BOTH channels
            "text_sim", "id_name_sim", "href_sim", "tag_compat",                // 9-12
            "landmark_match", "neighbor_sim", "parent_tag_match",               // 13-15
            "dup_count", "pool_density", "veto_opposing",                       // 16-18
            "heading_sim", "ancestor_sim", "attrbag_sim", "dup_ordinal_match",  // 19-22
            "identity_exact", "cand_label_blank", "base_label_blank"            // 23-25
    };

    /** Base-feature indices whose value may be unknown (NaN); each gets a missing flag appended to the model input. */
    public static final int[] NULLABLE = {9, 10, 11, 14, 15, 19, 20, 21, 22, 23};

    /** +1 = score must not decrease as the feature grows, -1 = must not increase, 0 = unconstrained. Length = model input width. */
    public static final int[] MONOTONE = {
            1, 1, 1, 1,
            1, 1, 1, 1,
            1,
            1, 1, 1, 1,
            1, 1, 1,
            0, 0, -1,
            1, 1, 1, 1,
            1, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    };

    public static final int N_BASE = BASE.length;
    public static final int N_MODEL = BASE.length + NULLABLE.length;

    public static final String[] MODEL_NAMES = new String[N_MODEL];
    static {
        System.arraycopy(BASE, 0, MODEL_NAMES, 0, N_BASE);
        for (int i = 0; i < NULLABLE.length; i++) MODEL_NAMES[N_BASE + i] = "missing:" + BASE[NULLABLE[i]];
        if (MONOTONE.length != N_MODEL) throw new IllegalStateException("MONOTONE length " + MONOTONE.length + " != " + N_MODEL);
    }

    /** SHA-256 over version + ordered model-input names + monotone directions (first 16 hex chars). */
    public static final String HASH = computeHash();

    private static String computeHash() {
        try {
            StringBuilder sb = new StringBuilder(VERSION);
            for (int i = 0; i < N_MODEL; i++) sb.append('|').append(MODEL_NAMES[i]).append(':').append(MONOTONE[i]);
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", d[i]));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Raw base vector (NaN = unknown) -> model input: NaN imputed to 0, then one 0/1 missing flag per nullable feature. */
    public static double[] toModelInput(double[] raw) {
        double[] x = new double[N_MODEL];
        for (int i = 0; i < N_BASE; i++) x[i] = Double.isNaN(raw[i]) ? 0.0 : raw[i];
        for (int k = 0; k < NULLABLE.length; k++) x[N_BASE + k] = Double.isNaN(raw[NULLABLE[k]]) ? 1.0 : 0.0;
        return x;
    }

    /** The layout as JSON, so trainers read names/nullable/monotone from the Java source of record instead of copying them. */
    public static String layoutJson() {
        StringBuilder sb = new StringBuilder("{\"version\":\"").append(VERSION).append("\",\"feature_hash\":\"").append(HASH).append("\",\"base\":[");
        for (int i = 0; i < N_BASE; i++) sb.append(i == 0 ? "" : ",").append('"').append(BASE[i]).append('"');
        sb.append("],\"nullable\":[");
        for (int i = 0; i < NULLABLE.length; i++) sb.append(i == 0 ? "" : ",").append(NULLABLE[i]);
        sb.append("],\"monotone\":[");
        for (int i = 0; i < MONOTONE.length; i++) sb.append(i == 0 ? "" : ",").append(MONOTONE[i]);
        return sb.append("]}").toString();
    }
}

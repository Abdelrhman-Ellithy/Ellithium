package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Baseline-vs-candidate structural comparison terms (internal to the healing package). Inputs are the structural signature the harvester
 * emits under the candidate key {@code struct} and the baseline captured with the same script, plus the nearest heading and landmark both
 * sides already carry:
 * <ul>
 *   <li>own text (direct text nodes only) vs full text, element child count, DOM depth, interactive descendants: separate a same-text
 *       wrapper from the element inside it;</li>
 *   <li>nearest heading, page landmark, parent child-tag skeleton: the element's neighbourhood, which survives rotating slot content;</li>
 *   <li>size-normalised geometry (document / viewport / landmark ratios, never raw pixels): a hero card vs a footer link;</li>
 *   <li>explicit label text ({@code label[for]} / {@code aria-labelledby}).</li>
 * </ul>
 * A term is {@code NaN} when either side does not carry its input (legacy or CSV-seeded baselines, candidates of other harvest paths):
 * the tree model routes missing values explicitly, so sparse baselines fall back to the other terms instead of reading a fake zero.
 */
final class StructuralTerms {
    private StructuralTerms() {}

    static final String[] NAMES = {"own_sim", "cc_d", "dep_d", "ia_d", "head_sim", "lm_same", "skel_sim",
            "gx_d", "gy_d", "gw_d", "gh_d", "lx_d", "ly_d", "lbl_sim"};
    static final int N = NAMES.length;

    private static final Gson GSON = new Gson();
    private static final java.lang.reflect.Type MAP = new TypeToken<Map<String, Object>>() {}.getType();

    /**
     * Parsed structural signature per baseline object (identity: ElementFingerprint has no value equality), weakly held so it goes with
     * the baseline. Was one global "last" slot: parallel heals over different baselines evicted each other on every call, each miss a
     * full Gson round trip of the baseline.
     */
    private static final Map<ElementFingerprint, java.util.Optional<Map<String, Object>>> STRUCT_BY_BASELINE =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * The baseline's structural signature, read from its persisted form (the same JSON the baseline store writes), so the model class keeps
     * no extra accessor. One parse per baseline object.
     */
    static Map<String, Object> baselineStruct(ElementFingerprint b) {
        if (b == null) return null;
        java.util.Optional<Map<String, Object>> known = STRUCT_BY_BASELINE.get(b);
        if (known != null) return known.orElse(null);
        Map<String, Object> s = null;
        try {
            JsonElement t = GSON.toJsonTree(b);
            if (t.isJsonObject()) {
                JsonObject o = t.getAsJsonObject();
                if (o.has("struct") && o.get("struct").isJsonObject()) s = GSON.fromJson(o.get("struct"), MAP);
            }
        } catch (RuntimeException ignored) {
            s = null;
        }
        STRUCT_BY_BASELINE.put(b, java.util.Optional.ofNullable(s));
        return s;
    }

    /** One row of {@link #N} terms; NaN marks a term whose input one side does not carry. */
    static double[] row(ElementFingerprint b, Map<String, Object> attrs) {
        double[] r = new double[N];
        java.util.Arrays.fill(r, Double.NaN);
        if (b == null || attrs == null) return r;
        Map<String, Object> bs = baselineStruct(b);
        Map<String, Object> cs = attrs.get("struct") instanceof Map<?, ?> m ? cast(m) : null;

        if (bs != null && cs != null) {
            String ob = str(bs, "own"), oc = str(cs, "own");
            if (ob != null && oc != null) r[0] = (ob.isEmpty() && oc.isEmpty()) ? 1.0 : (ob.isEmpty() || oc.isEmpty()) ? 0.0 : jaccard(tokens(ob), tokens(oc));
            r[1] = logDiff(num(bs, "cc"), num(cs, "cc"));
            double db = num(bs, "dep"), dc = num(cs, "dep");
            if (!Double.isNaN(db) && !Double.isNaN(dc)) r[2] = Math.min(20.0, Math.abs(db - dc));
            r[3] = logDiff(num(bs, "ia"), num(cs, "ia"));
            String kb = str(bs, "sk"), kc = str(cs, "sk");
            if (kb != null && kc != null && !kb.isEmpty() && !kc.isEmpty()) r[6] = multisetJaccard(kb.split(","), kc.split(","));
            r[7] = absDiff(num(bs, "gx"), num(cs, "gx"));
            r[8] = absDiff(num(bs, "gy"), num(cs, "gy"));
            r[9] = logRatio(num(bs, "gw"), num(cs, "gw"));
            r[10] = logRatio(num(bs, "gh"), num(cs, "gh"));
            r[11] = absDiff(num(bs, "lx"), num(cs, "lx"));
            r[12] = absDiff(num(bs, "ly"), num(cs, "ly"));
            String lb = str(bs, "lbl");
            if (lb != null && !lb.isEmpty()) {
                String lc = str(cs, "lbl");
                r[13] = (lc == null || lc.isEmpty()) ? 0.0 : jaccard(tokens(lb), tokens(lc));
            }
        }
        String hb = b.getNearestHeading();
        if (hb != null && !hb.isBlank()) {
            String hc = attrs.get("nearest-heading") == null ? null : String.valueOf(attrs.get("nearest-heading"));
            r[4] = (hc == null || hc.isBlank()) ? 0.0 : jaccard(tokens(hb), tokens(hc));
        }
        String lmB = b.effectiveLandmark();
        Object lmC = attrs.get("landmark");
        if (lmB != null && !lmB.isBlank() && lmC != null && !String.valueOf(lmC).isBlank()) {
            r[5] = lmB.trim().equalsIgnoreCase(String.valueOf(lmC).trim()) ? 1.0 : 0.0;
        }
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static double num(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : Double.NaN;
    }

    private static double absDiff(double a, double b) {
        return Double.isNaN(a) || Double.isNaN(b) ? Double.NaN : Math.abs(a - b);
    }

    private static double logDiff(double a, double b) {
        return Double.isNaN(a) || Double.isNaN(b) ? Double.NaN : Math.abs(Math.log1p(Math.max(0, a)) - Math.log1p(Math.max(0, b)));
    }

    private static double logRatio(double a, double b) {
        return Double.isNaN(a) || Double.isNaN(b) ? Double.NaN : Math.abs(Math.log((a + 1e-3) / (b + 1e-3)));
    }

    static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        if (s == null) return out;
        for (String t : s.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (!t.isEmpty()) out.add(t);
        return out;
    }

    static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) return 1.0;
        int inter = 0;
        for (String t : a) if (b.contains(t)) inter++;
        int union = a.size() + b.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    static double multisetJaccard(String[] a, String[] b) {
        Map<String, Integer> ca = new java.util.HashMap<>(), cb = new java.util.HashMap<>();
        for (String t : a) if (!t.isEmpty()) ca.merge(t, 1, Integer::sum);
        for (String t : b) if (!t.isEmpty()) cb.merge(t, 1, Integer::sum);
        Set<String> keys = new HashSet<>(ca.keySet());
        keys.addAll(cb.keySet());
        int inter = 0, union = 0;
        for (String k : keys) {
            int x = ca.getOrDefault(k, 0), y = cb.getOrDefault(k, 0);
            inter += Math.min(x, y);
            union += Math.max(x, y);
        }
        return union == 0 ? Double.NaN : (double) inter / union;
    }
}

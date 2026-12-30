package Ellithium.core.ai.fusion;

import Ellithium.core.ai.locators.LocatorTechniques;
import Ellithium.core.ai.models.AttrBag;
import Ellithium.core.ai.models.ElementFingerprint;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The single implementation of the {@link FusionFeatures} (the specification of record: trainers consume vectors emitted by this class,
 * never a re-implementation). One call scores a whole candidate pool against one baseline, so pool-relative features
 * (margins, z-score, label duplicates, pool density) are consistent. Reflow-invariant: nothing here reads a pixel, a DOM index or a box.
 *
 * <p>Token function shared by every similarity: camelCase split, lower-case, split on non-alphanumerics, keep tokens of length >= 2 and
 * drop all-digit tokens; similarity = Jaccard over token SETS, {@code NaN} when either set is empty (unknown is never 0).
 */
public final class FusionFeatureExtractor {
    private FusionFeatureExtractor() {}

    /** One pool candidate: harvested attributes plus the two upstream scores. */
    public record Candidate(Map<String, Object> attrs, double cosine, double s1) {}

    private static final Set<String> CLICKY_TAGS = Set.of("a", "button", "summary");
    private static final Set<String> CLICKY_INPUT_TYPES = Set.of("submit", "button", "reset", "image");
    private static final Set<String> CLICKY_ROLES = Set.of("button", "link");

    /** @return one base vector per candidate (see {@link FusionFeatures#BASE}); unknown values are NaN. */
    public static double[][] extract(ElementFingerprint baseline, List<Candidate> pool) {
        if (baseline == null) throw new IllegalArgumentException("fusion features need a baseline");
        int n = pool.size();
        double[][] out = new double[n][FusionFeatures.N_BASE];
        if (n == 0) return out;

        double[] cos = new double[n], s1 = new double[n];
        for (int i = 0; i < n; i++) { cos[i] = pool.get(i).cosine(); s1[i] = pool.get(i).s1(); }
        int cTop = argmax(cos), sTop = argmax(s1);
        double cMax = cos[cTop], sMax = s1[sTop];
        double cSecond = secondBest(cos, cTop), sSecond = secondBest(s1, sTop);
        double mean = mean(cos), sd = sd(cos, mean);
        double sMean = mean(s1), sSd = sd(s1, sMean);

        Map<String, Integer> labelCount = new HashMap<>(), tagCount = new HashMap<>();
        String[] labels = new String[n];
        for (int i = 0; i < n; i++) {
            Map<String, Object> a = pool.get(i).attrs();
            labels[i] = normalizedLabel(a);
            if (!labels[i].isEmpty()) labelCount.merge(labels[i], 1, Integer::sum);
            tagCount.merge(lower(str(a, "tag")), 1, Integer::sum);
        }

        String bLabel = labelOf(baseline);
        boolean bLabelBlank = tokens(bLabel).isEmpty();
        String bIdName = idName(baseline.getId(), baseline.getName());
        String bHrefPath = hrefPath(baseline.getHref());
        String bLm = baseline.effectiveLandmark();
        AttrBag bBag = baseline.bag();
        List<Map.Entry<String, String>> bEntries = bBag == null || bBag.isEmpty() ? List.of() : bBag.ranked();
        if (bEntries.size() > 5) bEntries = bEntries.subList(0, 5);

        for (int i = 0; i < n; i++) {
            Map<String, Object> a = pool.get(i).attrs();
            double[] f = out[i];
            f[0] = cos[i];
            f[1] = cos[i] - cMax;
            f[2] = cos[i] - (i == cTop ? cSecond : cMax);
            f[3] = (cos[i] - mean) / sd;
            f[4] = s1[i];
            f[5] = s1[i] - sMax;
            f[6] = s1[i] - (i == sTop ? sSecond : sMax);
            f[7] = (s1[i] - sMean) / sSd;
            f[8] = (i == cTop && i == sTop) ? 1.0 : 0.0;
            f[9] = jac(bLabel, labelOf(a));
            f[10] = jac(bIdName, idName(str(a, "id"), str(a, "name")));
            String cHref = str(a, "href");
            f[11] = (isBlank(baseline.getHref()) || isBlank(cHref)) ? Double.NaN : jac(bHrefPath, hrefPath(cHref));
            f[12] = tagCompat(baseline, a);
            String cLm = str(a, "landmark");
            boolean opposing = ElementFingerprint.isOpposingSemanticLandmark(bLm, cLm);
            f[13] = opposing ? -1.0 : ((!isBlank(bLm) && !isBlank(cLm) && bLm.equalsIgnoreCase(cLm)) ? 1.0 : 0.0);
            f[14] = jac(baseline.getNeighborText(), str(a, "neighbor_text"));
            String bPt = baseline.getParentTag(), cPt = str(a, "parent-tag");
            f[15] = (isBlank(bPt) || isBlank(cPt)) ? Double.NaN : (bPt.equalsIgnoreCase(cPt) ? 1.0 : 0.0);
            f[16] = labels[i].isEmpty() ? 0.0 : labelCount.getOrDefault(labels[i], 0);
            f[17] = Math.log1p(n) + 0.5 * Math.log1p(tagCount.getOrDefault(lower(str(a, "tag")), 0));
            f[18] = opposing ? 1.0 : 0.0;
            f[19] = jac(baseline.getNearestHeading(), str(a, "nearest-heading"));
            f[20] = jac(baseline.getAncestorLabel(), str(a, "ancestor-label"));
            f[21] = attrBagSim(bBag, bEntries, a);
            f[22] = dupOrdinalMatch(baseline, a);
            f[23] = identityExact(baseline, bIdName, bHrefPath, a);
            f[24] = labels[i].isEmpty() ? 1.0 : 0.0;
            f[25] = bLabelBlank ? 1.0 : 0.0;
        }
        return out;
    }

    /** NaN unless both sides carry a duplicate count/ordinal (an absent field is unknown, never a mismatch). */
    private static double dupOrdinalMatch(ElementFingerprint b, Map<String, Object> a) {
        if (b.getDupCount() < 2 || b.getDupOrdinal() < 0) return Double.NaN;
        if (!(a.get("dup-count") instanceof Number) || !(a.get("dup-ordinal") instanceof Number)) return Double.NaN;
        return b.dupOrdinalMatches(a) ? 1.0 : 0.0;
    }

    /** 1 if a stable (non-generated) id/name or the href path is carried over verbatim, 0 if not; NaN if the baseline has none. */
    private static double identityExact(ElementFingerprint b, String bIdName, String bHrefPath, Map<String, Object> a) {
        boolean hasId = !bIdName.isEmpty(), hasHref = !isBlank(bHrefPath);
        if (!hasId && !hasHref) return Double.NaN;
        if (hasId && (bIdName.equals(str(a, "id")) || bIdName.equals(str(a, "name")))) return 1.0;
        if (hasHref && bHrefPath.equals(hrefPath(str(a, "href")))) return 1.0;
        return 0.0;
    }

    private static double mean(double[] v) { double m = 0; for (double x : v) m += x; return m / v.length; }

    private static double sd(double[] v, double mean) {
        double var = 0;
        for (double x : v) var += (x - mean) * (x - mean);
        return Math.sqrt(var / v.length) + 1e-6;
    }

    // ---------------------------------------------------------------- feature helpers

    private static double attrBagSim(AttrBag bBag, List<Map.Entry<String, String>> bEntries, Map<String, Object> a) {
        if (bEntries.isEmpty()) return Double.NaN;
        AttrBag cBag = AttrBag.ofCandidate(a);
        if (cBag == null || cBag.isEmpty()) return Double.NaN;
        double tot = 0;
        for (Map.Entry<String, String> e : bEntries) tot += bBag.matchStrength(e.getKey(), e.getValue(), cBag);
        return tot / bEntries.size();
    }

    private static double tagCompat(ElementFingerprint b, Map<String, Object> a) {
        String bt = lower(b.getTagName()), ct = lower(str(a, "tag"));
        if (bt.isEmpty() || ct.isEmpty()) return 0.5;
        if (bt.equals(ct)) return 1.0;
        boolean bc = clicky(bt, lower(b.getType()), lower(b.getRole()));
        boolean cc = clicky(ct, lower(str(a, "type")), lower(str(a, "role")));
        return (bc && cc) ? 0.7 : 0.0;
    }

    private static boolean clicky(String tag, String type, String role) {
        return CLICKY_TAGS.contains(tag) || ("input".equals(tag) && CLICKY_INPUT_TYPES.contains(type)) || CLICKY_ROLES.contains(role);
    }

    private static String labelOf(ElementFingerprint b) {
        return join(b.getText(), b.getAriaLabel(), b.getAlt(), b.getValue(), b.getTitle(), b.getLabel(), b.getPlaceholder());
    }

    private static String labelOf(Map<String, Object> a) {
        return join(str(a, "text"), str(a, "aria-label"), str(a, "alt"), str(a, "value"), str(a, "title"), str(a, "label"), str(a, "placeholder"));
    }

    private static String normalizedLabel(Map<String, Object> a) {
        return labelOf(a).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private static String idName(String id, String name) {
        if (!isBlank(id) && !LocatorTechniques.isAutoGeneratedId(id)) return id;
        if (!isBlank(name) && !LocatorTechniques.isAutoGeneratedId(name)) return name;
        return "";
    }

    private static String hrefPath(String href) {
        if (href == null) return "";
        int q = href.indexOf('?'), h = href.indexOf('#');
        int cut = href.length();
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        return href.substring(0, cut);
    }

    // ---------------------------------------------------------------- tokens

    static Set<String> tokens(String s) {
        Set<String> out = new HashSet<>();
        if (s == null || s.isEmpty()) return out;
        String spaced = s.replaceAll("([a-z])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
        for (String t : spaced.split("[^a-z0-9]+")) {
            if (t.length() >= 2 && !t.chars().allMatch(Character::isDigit)) out.add(t);
        }
        return out;
    }

    static double jac(String x, String y) {
        Set<String> a = tokens(x), b = tokens(y);
        if (a.isEmpty() || b.isEmpty()) return Double.NaN;
        int inter = 0;
        for (String t : a) if (b.contains(t)) inter++;
        return (double) inter / (a.size() + b.size() - inter);
    }

    // ---------------------------------------------------------------- small utilities

    private static int argmax(double[] v) {
        int k = 0;
        for (int i = 1; i < v.length; i++) if (v[i] > v[k]) k = i;
        return k;
    }

    private static double secondBest(double[] v, int top) {
        if (v.length == 1) return v[top];
        double best = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < v.length; i++) if (i != top && v[i] > best) best = v[i];
        return best;
    }

    private static String str(Map<String, Object> a, String k) {
        Object o = a == null ? null : a.get(k);
        return o == null ? "" : o.toString();
    }

    private static String lower(String s) { return s == null ? "" : s.trim().toLowerCase(Locale.ROOT); }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    private static String join(String... parts) {
        List<String> keep = new ArrayList<>();
        for (String p : parts) if (!isBlank(p)) keep.add(p.trim());
        return String.join(" ", keep);
    }
}

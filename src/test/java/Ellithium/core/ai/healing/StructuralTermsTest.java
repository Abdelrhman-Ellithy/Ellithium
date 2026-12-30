package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;

/** Structural comparison terms (own text and subtree shape, neighbourhood, normalised geometry, label text) and the Tier-1 cross-region twin rule. */
public class StructuralTermsTest {
    private static final Gson G = new Gson();

    private static ElementFingerprint baseline(String json) { return G.fromJson(json, ElementFingerprint.class); }

    private static Map<String, Object> cand(Map<String, Object> struct, String heading, String landmark) {
        Map<String, Object> m = new HashMap<>();
        m.put("tag", "a");
        if (struct != null) m.put("struct", struct);
        if (heading != null) m.put("nearest-heading", heading);
        if (landmark != null) m.put("landmark", landmark);
        return m;
    }

    private static Map<String, Object> struct(String own, double cc, double dep, double ia, String sk, double gx, double gy, double gw, double gh, String lbl) {
        Map<String, Object> s = new HashMap<>();
        s.put("own", own); s.put("cc", cc); s.put("dep", dep); s.put("ia", ia); s.put("sk", sk);
        s.put("gx", gx); s.put("gy", gy); s.put("gw", gw); s.put("gh", gh); s.put("lbl", lbl);
        return s;
    }

    private static int idx(String name) {
        for (int i = 0; i < StructuralTerms.N; i++) if (StructuralTerms.NAMES[i].equals(name)) return i;
        throw new IllegalArgumentException(name);
    }

    @Test
    public void legacyBaselineWithoutSignatureYieldsMissingStructuralTerms() {
        ElementFingerprint b = baseline("{\"tagName\":\"a\",\"text\":\"Pricing\"}");
        double[] r = StructuralTerms.row(b, cand(struct("Pricing", 0, 9, 0, "a,a", .1, .1, .05, .02, ""), "Plans", "banner"));
        for (String n : new String[]{"own_sim", "cc_d", "dep_d", "ia_d", "skel_sim", "gx_d", "gy_d", "gw_d", "gh_d", "lbl_sim", "head_sim", "lm_same"})
            Assert.assertTrue(Double.isNaN(r[idx(n)]), n + " must be missing without the baseline input");
    }

    @Test
    public void ownTextSeparatesTheElementFromItsSameTextWrapper() {
        ElementFingerprint b = baseline("{\"tagName\":\"a\",\"text\":\"Sign in\",\"struct\":{\"own\":\"Sign in\",\"cc\":0,\"dep\":8,\"ia\":0,\"sk\":\"a,a,a\"}}");
        double[] inner = StructuralTerms.row(b, cand(struct("Sign in", 0, 8, 0, "a,a,a", 0, 0, 0, 0, ""), null, null));
        double[] wrapper = StructuralTerms.row(b, cand(struct("", 1, 7, 1, "div,ul", 0, 0, 0, 0, ""), null, null));
        Assert.assertEquals(inner[idx("own_sim")], 1.0, 1e-12);
        Assert.assertEquals(wrapper[idx("own_sim")], 0.0, 1e-12);
        Assert.assertEquals(inner[idx("cc_d")], 0.0, 1e-12);
        Assert.assertTrue(wrapper[idx("cc_d")] > 0.6);
        Assert.assertEquals(wrapper[idx("dep_d")], 1.0, 1e-12);
        Assert.assertTrue(wrapper[idx("ia_d")] > 0.6);
        Assert.assertEquals(inner[idx("skel_sim")], 1.0, 1e-12);
        Assert.assertEquals(wrapper[idx("skel_sim")], 0.0, 1e-12);
    }

    @Test
    public void neighbourhoodAndGeometryTerms() {
        ElementFingerprint b = baseline("{\"tagName\":\"a\",\"text\":\"Contact\",\"landmark\":\"banner\",\"nearestHeading\":\"Our company\","
                + "\"struct\":{\"own\":\"Contact\",\"cc\":0,\"dep\":6,\"ia\":0,\"sk\":\"a,a\",\"gx\":0.8,\"gy\":0.01,\"gw\":0.05,\"gh\":0.03,\"lbl\":\"\"}}");
        double[] header = StructuralTerms.row(b, cand(struct("Contact", 0, 6, 0, "a,a", 0.8, 0.012, 0.05, 0.03, ""), "Our company", "banner"));
        double[] footer = StructuralTerms.row(b, cand(struct("Contact", 0, 6, 0, "a,a,a,a", 0.1, 0.97, 0.04, 0.03, ""), "Legal", "contentinfo"));
        Assert.assertEquals(header[idx("lm_same")], 1.0, 1e-12);
        Assert.assertEquals(footer[idx("lm_same")], 0.0, 1e-12);
        Assert.assertEquals(header[idx("head_sim")], 1.0, 1e-12);
        Assert.assertEquals(footer[idx("head_sim")], 0.0, 1e-12);
        Assert.assertTrue(header[idx("gy_d")] < 0.01 && footer[idx("gy_d")] > 0.9);
        Assert.assertEquals(footer[idx("skel_sim")], 0.5, 1e-12);
        Assert.assertTrue(Double.isNaN(header[idx("lbl_sim")]), "no baseline label text: missing, not zero");
        Assert.assertTrue(Double.isNaN(header[idx("ly_d")]), "no landmark-relative offset on either side");
    }

    @Test
    public void explicitLabelText() {
        ElementFingerprint b = baseline("{\"tagName\":\"input\",\"struct\":{\"own\":\"\",\"lbl\":\"Email address\"}}");
        Assert.assertEquals(StructuralTerms.row(b, cand(struct("", 0, 5, 0, "label,input", 0, 0, 0, 0, "Email address"), null, null))[idx("lbl_sim")], 1.0, 1e-12);
        Assert.assertEquals(StructuralTerms.row(b, cand(struct("", 0, 5, 0, "label,input", 0, 0, 0, 0, ""), null, null))[idx("lbl_sim")], 0.0, 1e-12);
    }

    @Test
    public void signatureSurvivesPersistenceRoundTripAndIsNotASnapshotChange() {
        ElementFingerprint a = baseline("{\"tagName\":\"a\",\"text\":\"Docs\",\"struct\":{\"own\":\"Docs\",\"gy\":0.1}}");
        ElementFingerprint again = G.fromJson(G.toJson(a), ElementFingerprint.class);
        Assert.assertEquals(StructuralTerms.baselineStruct(again).get("own"), "Docs");
        ElementFingerprint moved = baseline("{\"tagName\":\"a\",\"text\":\"Docs\",\"struct\":{\"own\":\"Docs\",\"gy\":0.4}}");
        Assert.assertTrue(BaselineStore.sameSnapshot(a, moved), "layout ratios moving is not a new state of the element");
    }

    @Test
    public void crossRegionTwinOnlyForSameTextInAnOpposingRegion() {
        Assert.assertTrue(BaselineStore.crossRegionTwin("banner", "Contact", "contentinfo", " contact "), "header vs footer opposes");
        Assert.assertTrue(BaselineStore.crossRegionTwin("navigation", "Contact", "contentinfo", "Contact"), "nav vs footer opposes");
        Assert.assertTrue(BaselineStore.crossRegionTwin("contentinfo", "Help", "dialog", "Help"), "footer vs dialog opposes");
        Assert.assertFalse(BaselineStore.crossRegionTwin("banner", "Rent", "navigation", "Rent"), "a nav moved into / out of the header is the same top chrome");
        Assert.assertFalse(BaselineStore.crossRegionTwin("navigation", "Try for free", "banner", "Try for free"), "same top chrome, either direction");
        Assert.assertFalse(BaselineStore.crossRegionTwin("search", "Go", "banner", "Go"), "search is top chrome too");
        Assert.assertFalse(BaselineStore.crossRegionTwin("banner", "Contact", "banner", "Contact"), "same region");
        Assert.assertFalse(BaselineStore.crossRegionTwin("banner", "Contact", "contentinfo", "Contact us"), "different text");
        Assert.assertFalse(BaselineStore.crossRegionTwin("main", "Send", "contentinfo", "Send"), "main is not a grouped region");
        Assert.assertFalse(BaselineStore.crossRegionTwin("form", "Send", "contentinfo", "Send"), "form is not a grouped region");
        Assert.assertFalse(BaselineStore.crossRegionTwin("id:sidebar", "Send", "contentinfo", "Send"), "id anchors are not regions");
        Assert.assertFalse(BaselineStore.crossRegionTwin(null, "Contact", "contentinfo", "Contact"), "unknown baseline region");
        Assert.assertFalse(BaselineStore.crossRegionTwin("banner", null, "contentinfo", "Contact"), "text-less baseline");
    }
}

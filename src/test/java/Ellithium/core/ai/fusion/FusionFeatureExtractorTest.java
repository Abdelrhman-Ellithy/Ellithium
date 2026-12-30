package Ellithium.core.ai.fusion;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The feature definitions of record (see FusionFeatures): tokens/Jaccard with NaN-for-unknown, pool-relative features of both channels, landmark/tag rules, missing flags. */
public class FusionFeatureExtractorTest {

    private static ElementFingerprint fp(String json) { return new Gson().fromJson(json, ElementFingerprint.class); }

    private static Map<String, Object> cand(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private static FusionFeatureExtractor.Candidate c(Map<String, Object> a, double cos, double s1) { return new FusionFeatureExtractor.Candidate(a, cos, s1); }

    private static final int COS = 0, GAP = 1, MARGIN = 2, S1 = 4, S1GAP = 5, S1M = 6, S1Z = 7, BOTH = 8, TEXT = 9, IDN = 10, HREF = 11, TAG = 12, LM = 13,
            NEAR = 14, PARENT = 15, DUP = 16, DENS = 17, VETO = 18, HEAD = 19, ANC = 20, BAG = 21, ORD = 22, IDX = 23, CBLANK = 24, BBLANK = 25;

    private static int idx(String name) { for (int i = 0; i < FusionFeatures.N_BASE; i++) if (FusionFeatures.BASE[i].equals(name)) return i; return -1; }

    @Test
    public void indicesMatchTheLayoutOfRecord() {
        Assert.assertEquals(FusionFeatures.N_BASE, 26);
        Assert.assertEquals(idx("s1_gap_best"), S1GAP);
        Assert.assertEquals(idx("both_top"), BOTH);
        Assert.assertEquals(idx("parent_tag_match"), PARENT);
        Assert.assertEquals(idx("dup_ordinal_match"), ORD);
        Assert.assertEquals(idx("identity_exact"), IDX);
        Assert.assertEquals(idx("base_label_blank"), BBLANK);
        Assert.assertTrue(FusionFeatures.layoutJson().contains("\"feature_hash\":\"" + FusionFeatures.HASH + "\""));
    }

    @Test
    public void jaccardIsNaNWhenEitherSideIsEmptyAndTokensSplitCamelCase() {
        Assert.assertTrue(Double.isNaN(FusionFeatureExtractor.jac("", "save")));
        Assert.assertTrue(Double.isNaN(FusionFeatureExtractor.jac("12 34", "save")), "digits-only tokens are dropped");
        Assert.assertEquals(FusionFeatureExtractor.jac("saveOrder", "save order"), 1.0, 1e-12);
        Assert.assertEquals(FusionFeatureExtractor.jac("save order", "order cancel"), 1.0 / 3.0, 1e-12);
    }

    @Test
    public void poolRelativeFeaturesOfBothChannels() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"text\":\"Save order\"}");
        double[][] f = FusionFeatureExtractor.extract(b, List.of(
                c(cand("tag", "button", "text", "Save order"), 0.90, 0.80),
                c(cand("tag", "button", "text", "Save order"), 0.60, 0.20),
                c(cand("tag", "a", "text", "Cancel"), 0.30, 0.10)));
        Assert.assertEquals(f[0][COS], 0.90, 1e-12);
        Assert.assertEquals(f[0][GAP], 0.0, 1e-12, "the best candidate has no gap to itself");
        Assert.assertEquals(f[0][MARGIN], 0.30, 1e-12, "margin to the second best");
        Assert.assertEquals(f[1][GAP], -0.30, 1e-12);
        Assert.assertEquals(f[1][MARGIN], 0.60 - 0.90, 1e-12, "non-leaders compare against the leader");
        Assert.assertEquals(f[0][S1], 0.80, 1e-12);
        Assert.assertEquals(f[0][S1GAP], 0.0, 1e-12);
        Assert.assertEquals(f[1][S1GAP], -0.60, 1e-12);
        Assert.assertEquals(f[0][S1M], 0.60, 1e-12);
        double m = (0.8 + 0.2 + 0.1) / 3, sd = Math.sqrt(((0.8 - m) * (0.8 - m) + (0.2 - m) * (0.2 - m) + (0.1 - m) * (0.1 - m)) / 3) + 1e-6;
        Assert.assertEquals(f[0][S1Z], (0.8 - m) / sd, 1e-9);
        Assert.assertEquals(f[0][BOTH], 1.0, 0.0, "leader on both channels");
        Assert.assertEquals(f[1][BOTH], 0.0, 0.0);
        Assert.assertEquals(f[0][DUP], 2.0, 1e-12, "two candidates share the label 'save order'");
        Assert.assertEquals(f[2][DUP], 1.0, 1e-12);
        Assert.assertEquals(f[0][DENS], Math.log1p(3) + 0.5 * Math.log1p(2), 1e-12, "ln(1+pool) + 0.5*ln(1+same-tag count)");
    }

    @Test
    public void bothTopIsZeroWhenTheChannelsDisagree() {
        double[][] f = FusionFeatureExtractor.extract(fp("{\"tagName\":\"a\",\"text\":\"Home\"}"), List.of(
                c(cand("tag", "a", "text", "Home"), 0.9, 0.2), c(cand("tag", "a", "text", "Start"), 0.4, 0.8)));
        Assert.assertEquals(f[0][BOTH], 0.0, 0.0);
        Assert.assertEquals(f[1][BOTH], 0.0, 0.0);
    }

    @Test
    public void singleCandidateHasZeroMargins() {
        double[][] f = FusionFeatureExtractor.extract(fp("{\"tagName\":\"a\"}"), List.of(c(cand("tag", "a"), 0.7, 0.4)));
        Assert.assertEquals(f[0][MARGIN], 0.0, 1e-12);
        Assert.assertEquals(f[0][S1M], 0.0, 1e-12);
        Assert.assertEquals(f[0][GAP], 0.0, 1e-12);
        Assert.assertEquals(f[0][S1GAP], 0.0, 1e-12);
        Assert.assertEquals(f[0][BOTH], 1.0, 0.0);
    }

    @Test
    public void tagCompatibilityRules() {
        ElementFingerprint b = fp("{\"tagName\":\"button\"}");
        double[][] f = FusionFeatureExtractor.extract(b, List.of(
                c(cand("tag", "button"), 0.5, 0), c(cand("tag", "a"), 0.5, 0), c(cand("tag", "div"), 0.5, 0), c(cand("tag", "div", "role", "link"), 0.5, 0), c(cand(), 0.5, 0)));
        Assert.assertEquals(f[0][TAG], 1.0, 1e-12, "same tag");
        Assert.assertEquals(f[1][TAG], 0.7, 1e-12, "button vs a: both clickable");
        Assert.assertEquals(f[2][TAG], 0.0, 1e-12, "button vs plain div");
        Assert.assertEquals(f[3][TAG], 0.7, 1e-12, "div[role=link] is clickable");
        Assert.assertEquals(f[4][TAG], 0.5, 1e-12, "unknown tag -> neutral");
    }

    @Test
    public void landmarkMatchOpposingAndVeto() {
        ElementFingerprint b = fp("{\"tagName\":\"a\",\"landmark\":\"navigation\"}");
        double[][] f = FusionFeatureExtractor.extract(b, List.of(
                c(cand("tag", "a", "landmark", "navigation"), 0.5, 0), c(cand("tag", "a", "landmark", "contentinfo"), 0.5, 0), c(cand("tag", "a", "landmark", "main"), 0.5, 0), c(cand("tag", "a"), 0.5, 0)));
        Assert.assertEquals(f[0][LM], 1.0, 1e-12);
        Assert.assertEquals(f[1][LM], -1.0, 1e-12, "navigation vs contentinfo are opposing");
        Assert.assertEquals(f[1][VETO], 1.0, 1e-12);
        Assert.assertEquals(f[2][LM], 0.0, 1e-12, "unknown relation is neutral, not a veto");
        Assert.assertEquals(f[2][VETO], 0.0, 1e-12);
        Assert.assertEquals(f[3][LM], 0.0, 1e-12);
    }

    @Test
    public void absentContextIsUnknownNeverAMismatch() {
        // a sparse baseline (no parent tag, no duplicate info) must not penalise every candidate as a contradiction
        ElementFingerprint sparse = fp("{\"tagName\":\"button\",\"text\":\"Go\"}");
        double[] f = FusionFeatureExtractor.extract(sparse, List.of(c(cand("tag", "button", "text", "Go", "parent-tag", "form", "dup-count", 2, "dup-ordinal", 0), 0.8, 0.5)))[0];
        Assert.assertTrue(Double.isNaN(f[PARENT]), "baseline without a parent tag -> unknown");
        Assert.assertTrue(Double.isNaN(f[ORD]), "baseline without duplicate info -> unknown");
        ElementFingerprint rich = fp("{\"tagName\":\"button\",\"text\":\"Go\",\"parentTag\":\"form\",\"dupCount\":2,\"dupOrdinal\":1}");
        double[][] g = FusionFeatureExtractor.extract(rich, List.of(
                c(cand("tag", "button", "text", "Go", "parent-tag", "div", "dup-count", 2, "dup-ordinal", 0), 0.8, 0.5),
                c(cand("tag", "button", "text", "Go"), 0.7, 0.5)));
        Assert.assertEquals(g[0][PARENT], 0.0, 0.0, "both known and different -> mismatch");
        Assert.assertEquals(g[0][ORD], 0.0, 0.0, "both known and different ordinal -> mismatch");
        Assert.assertTrue(Double.isNaN(g[1][PARENT]), "candidate without a parent tag -> unknown");
        Assert.assertTrue(Double.isNaN(g[1][ORD]), "candidate without duplicate info -> unknown");
    }

    @Test
    public void identityExactNeedsAStableBaselineIdentity() {
        ElementFingerprint withId = fp("{\"tagName\":\"button\",\"id\":\"checkout\"}");
        double[][] f = FusionFeatureExtractor.extract(withId, List.of(c(cand("tag", "button", "id", "checkout"), 0.5, 0.5), c(cand("tag", "button", "id", "pay"), 0.5, 0.5)));
        Assert.assertEquals(f[0][IDX], 1.0, 0.0);
        Assert.assertEquals(f[1][IDX], 0.0, 0.0);
        ElementFingerprint withHref = fp("{\"tagName\":\"a\",\"href\":\"/cart?x=1\"}");
        Assert.assertEquals(FusionFeatureExtractor.extract(withHref, List.of(c(cand("tag", "a", "href", "/cart#top"), 0.5, 0.5)))[0][IDX], 1.0, 0.0, "href path ignores query/fragment");
        ElementFingerprint generated = fp("{\"tagName\":\"div\",\"id\":\"ember1234\"}");
        Assert.assertTrue(Double.isNaN(FusionFeatureExtractor.extract(generated, List.of(c(cand("tag", "div", "id", "ember1234"), 0.5, 0.5)))[0][IDX]),
                "a generated id is not stable identity -> unknown");
    }

    @Test
    public void labelBlankFlagsOnBothSides() {
        double[][] f = FusionFeatureExtractor.extract(fp("{\"tagName\":\"button\"}"), List.of(c(cand("tag", "button"), 0.5, 0.5), c(cand("tag", "button", "aria-label", "Search"), 0.5, 0.5)));
        Assert.assertEquals(f[0][CBLANK], 1.0, 0.0);
        Assert.assertEquals(f[1][CBLANK], 0.0, 0.0, "aria-label counts as a label");
        Assert.assertEquals(f[0][BBLANK], 1.0, 0.0);
        Assert.assertEquals(FusionFeatureExtractor.extract(fp("{\"tagName\":\"button\",\"text\":\"Go\"}"), List.of(c(cand("tag", "button"), 0.5, 0.5)))[0][BBLANK], 0.0, 0.0);
    }

    @Test
    public void unknownContextIsNaNAndGetsMissingFlags() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"text\":\"Go\"}");
        double[] raw = FusionFeatureExtractor.extract(b, List.of(c(cand("tag", "button", "text", "Go"), 0.8, 0.5)))[0];
        for (int i : FusionFeatures.NULLABLE) {
            if (i == TEXT) { Assert.assertEquals(raw[i], 1.0, 0.0, "both labels present"); continue; }
            Assert.assertTrue(Double.isNaN(raw[i]), FusionFeatures.BASE[i] + " should be unknown");
        }
        double[] x = FusionFeatures.toModelInput(raw);
        Assert.assertEquals(x.length, FusionFeatures.N_MODEL);
        for (int k = 0; k < FusionFeatures.NULLABLE.length; k++) {
            int i = FusionFeatures.NULLABLE[k];
            Assert.assertEquals(x[i], i == TEXT ? 1.0 : 0.0, 0.0, "NaN is imputed to 0");
            Assert.assertEquals(x[FusionFeatures.N_BASE + k], i == TEXT ? 0.0 : 1.0, 0.0, "missing flag of " + FusionFeatures.BASE[i]);
        }
    }

    @Test
    public void contextAndIdentityFeaturesFireWhenPresent() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"id\":\"checkout\",\"text\":\"Pay\",\"href\":\"/pay?x=1\",\"nearestHeading\":\"Billing details\","
                + "\"ancestorLabel\":\"Payment form\",\"neighborText\":\"total price\",\"parentTag\":\"form\",\"attrBag\":{\"data-testid\":\"pay-button\"},"
                + "\"dupCount\":2,\"dupOrdinal\":1}");
        double[] f = FusionFeatureExtractor.extract(b, List.of(c(cand("tag", "button", "id", "checkout", "text", "Pay", "href", "/pay?y=2", "nearest-heading", "Billing details",
                "ancestor-label", "Payment form", "neighbor_text", "total price", "parent-tag", "form", "attr-bag", Map.of("data-testid", "pay-button"),
                "dup-count", 2, "dup-ordinal", 1), 0.9, 0.9)))[0];
        Assert.assertEquals(f[TEXT], 1.0, 1e-12);
        Assert.assertEquals(f[IDN], 1.0, 1e-12);
        Assert.assertEquals(f[HREF], 1.0, 1e-12, "query string is ignored");
        Assert.assertEquals(f[HEAD], 1.0, 1e-12);
        Assert.assertEquals(f[ANC], 1.0, 1e-12);
        Assert.assertEquals(f[NEAR], 1.0, 1e-12);
        Assert.assertEquals(f[PARENT], 1.0, 1e-12);
        Assert.assertEquals(f[BAG], 1.0, 1e-12, "exact AttrBag entry");
        Assert.assertEquals(f[ORD], 1.0, 1e-12, "same duplicate count and ordinal");
        Assert.assertEquals(f[IDX], 1.0, 1e-12, "stable id carried over");
    }

    @Test(expectedExceptions = IllegalArgumentException.class)
    public void aBaselineIsRequired() {
        FusionFeatureExtractor.extract(null, List.of());
    }
}

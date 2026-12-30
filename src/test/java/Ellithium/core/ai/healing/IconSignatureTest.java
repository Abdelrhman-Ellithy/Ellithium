package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;

/** Pure-Java checks of the icon-signature evidence: matching, positive-only fusion credit, bit-identical no-op and persistence compatibility. */
public class IconSignatureTest {
    private static final Gson GSON = new Gson();

    private static ElementFingerprint fp(String json) { return GSON.fromJson(json, ElementFingerprint.class); }

    private static Map<String, Object> cand(String iconSig) {
        Map<String, Object> m = new HashMap<>();
        m.put("tag", "button");
        m.put("id", "nav-btn-7");
        m.put("class", "hdr-action");
        m.put("landmark", "banner");
        if (iconSig != null) m.put("icon-sig", iconSig);
        return m;
    }

    private static EnsembleHealer.FusionTerms terms(ElementFingerprint b, Map<String, Object> a) {
        double s1 = b.scoreSimilarityDetailed(a, null).clampedScore();
        return EnsembleHealer.fusionTerms(b, a, 0.61, s1, Double.NaN, 0.5, false, true, () -> false);
    }

    @Test
    public void sharingRequiresOneCommonIdentityOnBothSides() {
        Assert.assertTrue(EnsembleHealer.iconSignaturesShare("sprite:search", "sprite:search svgpath:0a1b2c3d"));
        Assert.assertTrue(EnsembleHealer.iconSignaturesShare("iconcls:search", "sprite:search"), "named tokens match across sources");
        Assert.assertTrue(EnsembleHealer.iconSignaturesShare("img:logo", "iconcls:cart img:logo"));
        Assert.assertTrue(EnsembleHealer.iconSignaturesShare("svgpath:0a1b2c3d", "svgpath:0a1b2c3d"));
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare("svgpath:0a1b2c3d", "sprite:0a1b2c3d"), "path hashes only match path hashes");
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare("sprite:search", "sprite:menu iconcls:x"));
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare("sprite:search", null));
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare(null, "sprite:search"));
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare(" ", "sprite:search"));
        Assert.assertFalse(EnsembleHealer.iconSignaturesShare("search", "search"), "untyped tokens are ignored");
    }

    @Test
    public void baselineWithoutIconTokensIsBitIdenticalWhateverTheCandidateCarries() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"id\":\"search-old\",\"className\":\"hdr-search\",\"landmark\":\"banner\"}");
        EnsembleHealer.FusionTerms plain = terms(b, cand(null));
        Assert.assertEquals(terms(b, cand("sprite:search iconcls:search")), plain);
        Assert.assertEquals(ParametricFusion.termRow(b, cand("sprite:search"), 0.61), ParametricFusion.termRow(b, cand(null), 0.61));
        Assert.assertEquals(b.scoreSimilarityDetailed(cand("sprite:search"), null), b.scoreSimilarityDetailed(cand(null), null));
    }

    @Test
    public void sharedIconFillsTheRareTermAndADifferentIconIsNeverAPenalty() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"id\":\"search-old\",\"className\":\"hdr-search\",\"landmark\":\"banner\","
                + "\"iconSig\":\"sprite:search\"}");
        EnsembleHealer.FusionTerms none = terms(b, cand(null));
        EnsembleHealer.FusionTerms other = terms(b, cand("sprite:menu"));
        EnsembleHealer.FusionTerms same = terms(b, cand("iconcls:menu sprite:search"));
        Assert.assertEquals(other, none, "a different icon changes nothing");
        Assert.assertEquals(none.rareBonus(), 0.0);
        Assert.assertEquals(same.rareBonus(), 0.06, 1e-12);
        Assert.assertEquals(same.baseFused(), none.baseFused(), 0.0, "only the rare-evidence term moves");
        double[] row = ParametricFusion.termRow(b, cand("sprite:search"), 0.61);
        Assert.assertEquals(row[ParametricFusion.RARE] / 0.06, 1.0, 1e-12, "the parametric RARE feature saturates at 1");
    }

    @Test
    public void visibleTextOnEitherSideDisablesTheIconCredit() {
        ElementFingerprint b = fp("{\"tagName\":\"button\",\"text\":\"Search\",\"iconSig\":\"sprite:search\"}");
        Map<String, Object> c = cand("sprite:search");
        c.put("text", "Search");
        Assert.assertNotEquals(terms(b, c).rareBonus(), 0.06);
        ElementFingerprint b2 = fp("{\"tagName\":\"button\",\"iconSig\":\"sprite:search\"}");
        Map<String, Object> c2 = cand("sprite:search");
        c2.put("text", "Find");
        Assert.assertEquals(terms(b2, c2).rareBonus(), terms(b2, withoutIcon(c2)).rareBonus());
    }

    private static Map<String, Object> withoutIcon(Map<String, Object> m) {
        Map<String, Object> c = new HashMap<>(m);
        c.remove("icon-sig");
        return c;
    }

    @Test
    public void storedBaselinesWithoutTheFieldStillLoadAndNewOnesRoundTrip() {
        ElementFingerprint legacy = fp("{\"tagName\":\"a\",\"id\":\"logo\",\"rareClasses\":\"brand-mark\"}");
        Assert.assertNull(legacy.getIconSig());
        Assert.assertEquals(legacy.getRareClasses(), "brand-mark");
        legacy.setIconSig("img:logo svgpath:89abcdef");
        ElementFingerprint back = fp(GSON.toJson(legacy));
        Assert.assertEquals(back.getIconSig(), "img:logo svgpath:89abcdef");
        Assert.assertFalse(GSON.toJson(fp("{\"tagName\":\"a\"}")).contains("iconSig"), "absent signatures are not serialised");
    }
}

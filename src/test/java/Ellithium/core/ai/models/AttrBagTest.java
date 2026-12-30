package Ellithium.core.ai.models;

import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The unified attribute channel: zero-config discovery, pattern-based identity weight, word-boundary key+value matching. */
public class AttrBagTest {

    private static Map<String, String> m(String... kv) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) out.put(kv[i], kv[i + 1]);
        return out;
    }

    private static ElementFingerprint fp(String json) {
        return new Gson().fromJson(json, ElementFingerprint.class);
    }

    @Test
    public void tokens_splitCamelCaseHyphenUnderscoreAndDigits() {
        Assert.assertEquals(AttrBag.tokens("dataItemPrice"), List.of("data", "item", "price"));
        Assert.assertEquals(AttrBag.tokens("product-price_id"), List.of("product", "price", "id"));
        Assert.assertEquals(AttrBag.tokens("item2key"), List.of("item", "key"));
    }

    @Test
    public void identityPattern_isMatchedOnTokenBoundaries_notSubstrings() {
        for (String k : new String[]{"data-testid", "product-price-id", "item-key", "qa-field", "e2e", "data-component", "cy", "id", "name"}) {
            Assert.assertTrue(AttrBag.isIdentityKey(k), k);
        }
        for (String k : new String[]{"width", "hidden", "tabindex", "valid", "console"}) {
            Assert.assertFalse(AttrBag.isIdentityKey(k), k + " must not match 'id'/'key' as a substring");
        }
        Assert.assertTrue(AttrBag.isTestingKey("data-cy"));
        Assert.assertTrue(AttrBag.isTestingKey("qa-field"));
        Assert.assertFalse(AttrBag.isTestingKey("product-price-id"));
    }

    @Test
    public void bag_keepsEveryNonNoiseAttribute_dataAndNonData_dropsNoiseAndGeneratedValues() {
        AttrBag b = AttrBag.of(m(
                "id", "checkout", "name", "q", "data-testid", "save-btn", "product-price-id", "whole", "item-key", "k-alpha",
                "class", "btn", "style", "x", "href", "/a", "aria-label", "Save", "onclick", "go()", "data-ellithium-pick", "1",
                "data-row-id", "8f3b2c1d-9a77-4e0a-b5c4-0123456789ab", "data-n", "123456", "_ngcontent-c1", "x"));
        Assert.assertEquals(b.get("id"), "checkout");
        Assert.assertEquals(b.get("data-testid"), "save-btn");
        Assert.assertEquals(b.get("product-price-id"), "whole", "non-data custom attributes are first-class");
        Assert.assertEquals(b.get("item-key"), "k-alpha");
        for (String dropped : new String[]{"class", "style", "href", "aria-label", "onclick", "data-ellithium-pick", "data-row-id", "data-n", "_ngcontent-c1"}) {
            Assert.assertNull(b.get(dropped), dropped);
        }
    }

    @Test
    public void ranked_putsTestingAttributesBeforeIdBeforeNameBeforeOtherIdentityKeys() {
        AttrBag b = AttrBag.of(m("item-key", "k", "name", "n", "id", "i", "qa-field", "q"));
        Assert.assertEquals(b.ranked().stream().map(Map.Entry::getKey).toList(), List.of("qa-field", "id", "name", "item-key"));
    }

    @Test
    public void matchStrength_exact_renamedKey_partialValue_andCrossKeySubText() {
        AttrBag cand = AttrBag.of(m("price-id", "item-whole", "data-region", "emea"));
        AttrBag base = AttrBag.EMPTY;
        Assert.assertEquals(base.matchStrength("data-region", "emea", cand), 1.0, 1e-9);
        Assert.assertEquals(base.matchStrength("area", "emea", cand), 0.667, 1e-3, "same value under a renamed key");
        // data-item-price="whole"  <->  price-id="item-whole": different keys, shared word-boundary key+value tokens
        double cross = base.matchStrength("data-item-price", "whole", cand);
        Assert.assertEquals(cross, 0.4, 1e-9, "partial semantic match on key+value tokens");
        Assert.assertEquals(base.matchStrength("price-id", "item", cand), 0.5, 1e-9, "same key, word-boundary partial value");
        Assert.assertEquals(base.matchStrength("data-zzz", "unrelated", cand), 0.0, 1e-9);
        Assert.assertEquals(base.matchStrength("mail", "email", AttrBag.of(m("mail", "emailer"))), 0.0, 1e-9, "no raw substring matching");
    }

    @Test
    public void fingerprint_bag_foldsLegacyFields_soOldBaselinesKeepWorking() {
        ElementFingerprint legacy = fp("{\"tagName\":\"button\",\"id\":\"buy\",\"dataTestId\":\"buy-now\",\"dataQa\":\"qa-buy\","
                + "\"customDataAttrs\":{\"data-automation-id\":\"buy-cta\"}}");
        AttrBag b = legacy.bag();
        Assert.assertEquals(b.get("id"), "buy");
        Assert.assertEquals(b.get("data-testid"), "buy-now");
        Assert.assertEquals(b.get("data-qa"), "qa-buy");
        Assert.assertEquals(b.get("data-automation-id"), "buy-cta");
    }

    @Test
    public void fingerprint_score_usesOneGenericChannel_andRewardsPartialKeyValueMatches() {
        ElementFingerprint base = fp("{\"tagName\":\"span\",\"attrBag\":{\"data-item-price\":\"whole\"}}");
        Map<String, Object> exact = Map.of("tag", "span", "attr-bag", Map.of("data-item-price", "whole"));
        Map<String, Object> partial = Map.of("tag", "span", "attr-bag", Map.of("price-id", "item-whole"));
        Map<String, Object> none = Map.of("tag", "span", "attr-bag", Map.of("data-zzz", "other"));
        double se = base.scoreSimilarity(exact, null), sp = base.scoreSimilarity(partial, null), sn = base.scoreSimilarity(none, null);
        Assert.assertTrue(se > sp && sp > sn, "exact > partial key+value > unrelated: " + se + " " + sp + " " + sn);
    }

    @Test
    public void mergedMemberClasses_countTowardTheNodeClassIdentity() {
        ElementFingerprint base = fp("{\"tagName\":\"a\",\"className\":\"icp-nav-link-inner\"}");
        Map<String, Object> plain = Map.of("tag", "a", "class", "nav-a nav-a-2");
        Map<String, Object> merged = Map.of("tag", "a", "class", "nav-a nav-a-2", "merged-classes", "icp-nav-link-inner");
        Assert.assertTrue(base.scoreSimilarity(merged, null) > base.scoreSimilarity(plain, null),
                "classes of elements merged into the node must keep contributing to its identity");
    }

    @Test
    public void contextFeatures_areExtractedButNotAppliedToTheScore() {
        ElementFingerprint base = fp("{\"tagName\":\"button\",\"id\":\"header_signup\",\"nearestHeading\":\"Join today\",\"ancestorLabel\":\"Account\","
                + "\"dupCount\":2,\"dupOrdinal\":1}");
        Map<String, Object> cand = new LinkedHashMap<>();
        cand.put("tag", "button");
        cand.put("landmark", "banner");
        cand.put("nearest-heading", "Join today");
        cand.put("ancestor-label", "Account");
        cand.put("dup-count", 2);
        cand.put("dup-ordinal", 1);
        ElementFingerprint.ContextFeatures cf = base.contextFeatures(cand);
        Assert.assertEquals(cf.headingSim(), 1.0, 1e-9);
        Assert.assertEquals(cf.ancestorLabelSim(), 1.0, 1e-9);
        Assert.assertEquals(cf.sectionAgreement(), 1.0, 1e-9, "id word 'header' agrees with the banner landmark");
        Assert.assertTrue(cf.dupOrdinalMatch());
        Map<String, Object> bare = new LinkedHashMap<>(cand);
        bare.remove("nearest-heading"); bare.remove("ancestor-label"); bare.remove("dup-count"); bare.remove("dup-ordinal"); bare.remove("landmark");
        Assert.assertEquals(base.scoreSimilarity(cand, null), base.scoreSimilarity(bare, null), 1e-9,
                "extracted context must not change the frozen v2 score");
    }
}

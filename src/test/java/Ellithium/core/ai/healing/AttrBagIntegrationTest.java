package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.openqa.selenium.By;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tier-1 uniqueness evidence, fast-path emission and strategy weights all read the one attribute bag. */
public class AttrBagIntegrationTest {

    private static ElementFingerprint fp(String json) {
        return new Gson().fromJson(json, ElementFingerprint.class);
    }

    private static Map<String, Object> cand(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i].toString(), kv[i + 1]);
        return m;
    }

    // ---- Tier-1: decisive only with unique evidence --------------------------------------------------------------------

    @Test
    public void uniqueEvidence_anyAttributeKeyValue_withDocumentFrequencyOne() {
        ElementFingerprint base = fp("{\"tagName\":\"a\",\"attrBag\":{\"product-price-id\":\"whole\"},\"className\":\"nav-link\"}");
        Map<String, Object> winner = cand("tag", "a", "attr-bag", Map.of("product-price-id", "whole"), "class", "nav-link");
        Map<String, Object> other = cand("tag", "a", "attr-bag", Map.of("product-price-id", "half"), "class", "nav-link");
        Assert.assertTrue(BaselineStore.hasUniqueIdentityEvidence(base, winner, List.of(winner, other)),
                "the non-data attribute value is unique even though the class is shared");
    }

    @Test
    public void sharedEvidence_isNeverDecisive() {
        ElementFingerprint base = fp("{\"tagName\":\"h2\",\"className\":\"section-title\",\"text\":\"Plans\"}");
        Map<String, Object> a = cand("tag", "h2", "class", "section-title", "text", "Plans");
        Map<String, Object> b = cand("tag", "h2", "class", "section-title", "text", "Plans");
        Assert.assertFalse(BaselineStore.hasUniqueIdentityEvidence(base, a, List.of(a, b)),
                "class and text shared by two candidates cannot be decisive");
    }

    @Test
    public void uniqueClassSignature_orUniqueLabel_stillCountsAsEvidence() {
        ElementFingerprint base = fp("{\"tagName\":\"a\",\"className\":\"IntuitBrandMark\",\"text\":\"Pricing\"}");
        Map<String, Object> winner = cand("tag", "a", "class", "IntuitBrandMark", "text", "Pricing");
        Map<String, Object> other = cand("tag", "a", "class", "footer-link", "text", "Contact");
        Assert.assertTrue(BaselineStore.hasUniqueIdentityEvidence(base, winner, List.of(winner, other)));
    }

    // ---- emission: no attribute names are special-cased -----------------------------------------------------------------

    @Test
    public void fastPath_emitsFromTheBag_testingBeforeIdBeforeNameBeforeOtherIdentityKeys() {
        Assert.assertEquals(HealedLocatorBuilder.fastPathLocator(cand("id", "x1y", "name", "e", "attr-bag", Map.of("qa-field", "email"))),
                By.cssSelector("[qa-field='email']"));
        Assert.assertEquals(HealedLocatorBuilder.fastPathLocator(cand("id", "loginBtn", "name", "n")), By.id("loginBtn"));
        Assert.assertEquals(HealedLocatorBuilder.fastPathLocator(cand("name", "q")), By.name("q"));
        Assert.assertEquals(HealedLocatorBuilder.fastPathLocator(cand("attr-bag", Map.of("product-price-id", "whole"), "tag", "span")),
                By.cssSelector("[product-price-id='whole']"));
        Assert.assertNull(HealedLocatorBuilder.fastPathLocator(cand("width", "100", "tag", "span")), "no identity attribute, no fast path");
    }

    // ---- Tier-2 cold-start strategies and weights ---------------------------------------------------------------------

    @Test
    public void strategyWeight_goldForAnyIdentityKeyEqualToTheSemanticName_silverWhenGenerated() {
        double gold = SemanticLocatorResolver.strategyWeightForAttrs(cand("item-key", "checkout"), List.of("checkout"));
        Assert.assertEquals(gold, 1.0, 1e-9);
        double silver = SemanticLocatorResolver.strategyWeightForAttrs(cand("item-key", "checkout-12345"), List.of("checkout-12345"));
        Assert.assertEquals(silver, 0.75, 1e-9, "a generated identifier is demoted, not discarded");
    }

    @Test
    public void coldStartStrategies_useTwoPatternBasedXPathsInsteadOfNamedAttributes() {
        List<By> bys = new ArrayList<>();
        for (Object attempt : SemanticLocatorResolver.buildStrategies(List.of("checkout"), SemanticLocatorResolver.ElementCategory.CLICK, false, null, null)) {
            try {
                java.lang.reflect.Field f = attempt.getClass().getDeclaredField("locator");
                f.setAccessible(true);
                bys.add((By) f.get(attempt));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
        long identityXPaths = bys.stream().filter(b -> b.toString().contains("starts-with(name(),'data-')")).count();
        Assert.assertEquals(identityXPaths, 2L, "exact + contains over identity-pattern attribute names");
        Assert.assertTrue(bys.stream().noneMatch(b -> b.toString().contains("[data-testid=") || b.toString().contains("[data-cy=")),
                "no per-name CSS switchboard remains");
    }
}

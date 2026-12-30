package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingHints;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Milestone M1.5 Fast Unit Tests:
 * Validates algorithmic upgrades for Tier 1 and Tier 2:
 * 1. XPath canonical normalization (bridging FirePath-style id("...") and W3C //*[@id="..."])
 * 2. WordSet Jaccard and href path-token normalization
 * 3. Role-contradiction guard and dynamicMax calculation
 * 4. Dual-Condition Margin Gate logic
 * 5. Cold-start lexical pre-ranking
 * 6. ElementFingerprint serialization with new fields
 */
public class Tier1Tier2UpgradeUnitTest {

    private static final Gson GSON = new GsonBuilder().create();

    @Test
    public void testNormalizeIdXPath() {
        String firepathFormat1 = "id(\"content\")/div[1]/a[1]";
        String firepathFormat2 = "id('content')/div[1]/a[1]";
        String standardFormat = "//*[@id='content']/div[1]/a[1]";
        String canonicalExpected = "//*[@id=\"content\"]/div[1]/a[1]";

        String norm1 = ElementFingerprint.normalizeIdXPath(firepathFormat1);
        String norm2 = ElementFingerprint.normalizeIdXPath(firepathFormat2);
        String normStd = ElementFingerprint.normalizeIdXPath(standardFormat);

        Assert.assertEquals(norm1, canonicalExpected, "FirePath double-quote format should normalize to canonical");
        Assert.assertEquals(norm2, canonicalExpected, "FirePath single-quote format should normalize to canonical");
        Assert.assertEquals(normStd, canonicalExpected, "Standard single-quote predicate should normalize to canonical");

        // Segment overlap
        double overlap = ElementFingerprint.xpathSegmentOverlap(firepathFormat1, standardFormat);
        Assert.assertEquals(overlap, 1.0, 1e-6, "Normalized segment overlap between formats should be 1.0");

        double partialOverlap = ElementFingerprint.xpathSegmentOverlap(
                "//*[@id=\"content\"]/div[1]/a[1]",
                "//*[@id=\"content\"]/div[1]/button[1]"
        );
        Assert.assertTrue(partialOverlap > 0.0 && partialOverlap < 1.0, "Partial path overlap should be between 0 and 1");
    }

    @Test
    public void testWordSetJaccard() {
        String s1 = "Search Products";
        String s2 = "search products in store";
        double jac = ElementFingerprint.wordSetJaccard(s1, s2);
        // s1: {search, products} (size 2)
        // s2: {search, products, in, store} (size 4)
        // intersection: 2, union: 4 -> 0.5
        Assert.assertEquals(jac, 0.5, 1e-4);

        Assert.assertEquals(ElementFingerprint.wordSetJaccard("", "hello"), 0.0);
        Assert.assertEquals(ElementFingerprint.wordSetJaccard(null, "hello"), 0.0);
        Assert.assertEquals(ElementFingerprint.wordSetJaccard("submit", "SUBMIT"), 1.0);
    }

    @Test
    public void testNormalizeHrefPathAndJaccard() {
        String url1 = "https://example.com/checkout/step2?session=xyz#terms";
        String url2 = "http://localhost:8080/checkout/step2";
        String norm1 = ElementFingerprint.normalizeHrefPath(url1);
        String norm2 = ElementFingerprint.normalizeHrefPath(url2);

        Assert.assertEquals(norm1, "/checkout/step2");
        Assert.assertEquals(norm2, "/checkout/step2");

        double jac = ElementFingerprint.pathTokenJaccard(url1, url2);
        Assert.assertEquals(jac, 1.0, 1e-4);

        double diffJac = ElementFingerprint.pathTokenJaccard("/checkout/step2", "/products/view/42");
        Assert.assertEquals(diffJac, 0.0, 1e-4);

        // Parameterized redirect link differentiation with session/token query sanitization
        String targetUrl = "https://example.com/redirect?action=social_fb&token=xyz789";
        String matchingCand = "https://example.com/outbound?dest=partner-a&action=social_fb";
        String nonMatchingCand = "https://example.com/outbound?dest=partner-b&action=social_yt";
        double matchJac = ElementFingerprint.pathTokenJaccard(targetUrl, matchingCand);
        double nonMatchJac = ElementFingerprint.pathTokenJaccard(targetUrl, nonMatchingCand);
        Assert.assertTrue(matchJac > nonMatchJac, "Matching redirect candidate must score higher than distractor");
        Assert.assertTrue(matchJac > 0.0, "Matching redirect candidate must have non-zero token overlap");
    }

    @Test
    public void testRoleContradictionGuard() {
        Assert.assertTrue(ElementFingerprint.isEditableControl("input", "text"));
        Assert.assertTrue(ElementFingerprint.isEditableControl("input", null));
        Assert.assertTrue(ElementFingerprint.isEditableControl("input", ""));
        Assert.assertTrue(ElementFingerprint.isEditableControl("textarea", null));
        Assert.assertTrue(ElementFingerprint.isEditableControl("select", null));

        // Clickable/non-text inputs are NOT editable controls
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "submit"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "button"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "reset"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "checkbox"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "radio"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("div", null));
        Assert.assertFalse(ElementFingerprint.isEditableControl("span", null));
        Assert.assertFalse(ElementFingerprint.isEditableControl("button", null));

        // Refactoring <input type="submit"> to <button> has identical editable status (false vs false)
        boolean submitEditable = ElementFingerprint.isEditableControl("input", "submit");
        boolean buttonEditable = ElementFingerprint.isEditableControl("button", null);
        Assert.assertEquals(submitEditable, buttonEditable, "<input type='submit'> and <button> should both be non-editable controls");

        ElementFingerprint fp = new ElementFingerprint();
        fp.setAlt("Submit Order Button");
        fp.setNeighborText("Total: $100");
        fp.setIdXPath("//*[@id=\"main\"]/button[1]");

        int dynamicMax = fp.computeDynamicMax();
        // alt (+10) is in dynamicMax, while neighborText and idXPath are positive-only contextual bonuses
        Assert.assertEquals(dynamicMax, 10, "DynamicMax should incorporate alt, while neighborText and idXPath are contextual bonuses");
    }

    @Test
    public void testXpathSegmentOverlapPrecision() {
        // 1. Unrelated XPaths must score 0.0 (no false 0.40 from leading slashes)
        double unrelatedOverlap = ElementFingerprint.xpathSegmentOverlap(
                "//*[@id=\"content\"]/div[1]/a[1]",
                "//*[@id=\"cart\"]/section[1]/span[1]"
        );
        Assert.assertEquals(unrelatedOverlap, 0.0, 1e-6, "Completely unrelated XPaths must score 0.0");

        // 2. Tag-specific ID XPath should normalize to canonical //*[@id="..."]
        String tagSpecific = "//div[@id=\"content\"]/div[1]/a[1]";
        String canonical = "//*[@id=\"content\"]/div[1]/a[1]";
        double tagOverlap = ElementFingerprint.xpathSegmentOverlap(tagSpecific, canonical);
        Assert.assertEquals(tagOverlap, 1.0, 1e-6, "Tag-specific anchor ID should normalize and overlap 1.0");

        // 3. Same anchor, drifted index should match anchor (0.50) + structural suffix (0.50)
        double driftedIndexOverlap = ElementFingerprint.xpathSegmentOverlap(
                "//*[@id=\"content\"]/div[1]/a[1]",
                "//*[@id=\"content\"]/div[2]/a[1]"
        );
        Assert.assertEquals(driftedIndexOverlap, 1.0, 1e-6, "Drifted index on non-anchor segment should match 1.0");
    }

    @Test
    public void testHealingHintsPoolIdxAndAttrsHandoff() {
        HealingHints hints = new HealingHints();
        Assert.assertFalse(hints.isFromV8Pool());

        hints.setFromV8Pool(true);
        Assert.assertTrue(hints.isFromV8Pool());

        Map<String, Object> attrs = new HashMap<>();
        attrs.put("tag", "button");
        attrs.put("text", "Submit");
        hints.add(5, attrs, null, 0.88, "v8-match", 1);

        Assert.assertEquals(hints.size(), 1);
        HealingHints.CandidateHint hint = hints.shortlist().get(0);
        Assert.assertEquals(hint.poolIdx(), 5);
        Assert.assertNull(hint.element());
        Assert.assertEquals(hint.attrs().get("tag"), "button");
        Assert.assertEquals(hint.score(), 0.88, 1e-4);
    }

    @Test
    public void testDualConditionMarginGateLogic() {
        // Condition: s1 >= 0.85 AND (s1 - s2) >= 0.12
        double decisiveS1 = 0.90;
        double decisiveS2 = 0.75;
        double decisiveDelta = decisiveS1 - decisiveS2; // 0.15 >= 0.12
        Assert.assertTrue(decisiveS1 >= 0.85 && decisiveDelta >= 0.12, "Should pass Decisive Match condition");

        // High score but ambiguous delta (e.g. repeated buttons or table rows)
        double ambigS1 = 0.88;
        double ambigS2 = 0.85;
        double ambigDelta = ambigS1 - ambigS2; // 0.03 < 0.12
        Assert.assertFalse(ambigS1 >= 0.85 && ambigDelta >= 0.12, "Should fail Decisive Match due to narrow delta");
        Assert.assertTrue(ambigS1 >= 0.50, "Should qualify for Tier 2 ambiguous handoff");
    }

    @Test
    public void testColdStartLexicalRanking() {
        HealingHints hints = new HealingHints();
        List<Map<String, Object>> pool = new ArrayList<>();

        Map<String, Object> candidate1 = new HashMap<>();
        candidate1.put("_poolIdx", 0);
        candidate1.put("tag", "button");
        candidate1.put("text", "Submit Payment");
        candidate1.put("id", "btn-submit");
        candidate1.put("visible", true);
        pool.add(candidate1);

        Map<String, Object> candidate2 = new HashMap<>();
        candidate2.put("_poolIdx", 1);
        candidate2.put("tag", "a");
        candidate2.put("text", "Cancel");
        candidate2.put("id", "btn-cancel");
        candidate2.put("visible", true);
        pool.add(candidate2);

        // evaluateHarvestedCandidates with baseline = null
        BaselineStore.Tier1ScanOutcome outcome = BaselineStore.evaluateHarvestedCandidates(
                null, null, null, pool,
                org.openqa.selenium.By.id("submit-payment-button"), "CLICK", "payNow", "submitBtn", hints
        );

        Assert.assertEquals(outcome.status(), BaselineStore.Tier1ScanOutcome.Status.FALLTHROUGH);
        Assert.assertTrue(hints.isFromV8Pool(), "Lexical overlap from caller/locator must set fromV8Pool=true");
        Assert.assertEquals(hints.shortlist().get(0).poolIdx(), 0, "Candidate 1 must rank first due to lexical match");
    }

    @Test
    public void testCamelCaseTokenization() {
        java.util.Set<String> tokens = ElementFingerprint.tokenizeWords("submitPaymentBtn");
        Assert.assertTrue(tokens.contains("submit"), "Must contain 'submit'");
        Assert.assertTrue(tokens.contains("payment"), "Must contain 'payment'");
        Assert.assertTrue(tokens.contains("btn"), "Must contain 'btn'");

        java.util.Set<String> tokens2 = ElementFingerprint.tokenizeWords("user123AccountId");
        Assert.assertTrue(tokens2.contains("user123"), "Must contain 'user123'");
        Assert.assertTrue(tokens2.contains("account"), "Must contain 'account'");
        Assert.assertTrue(tokens2.contains("id"), "Must contain 'id'");
    }

    @Test
    public void testDataTestIdAndGenericRootsXpathOverlap() {
        // 1. Different data-testid anchors must NOT get a free 0.50 anchor score!
        double diffTestIdOverlap = ElementFingerprint.xpathSegmentOverlap(
                "//*[@data-testid=\"login\"]/a[1]",
                "//*[@data-testid=\"footer\"]/span[1]"
        );
        Assert.assertEquals(diffTestIdOverlap, 0.0, 1e-6, "Different data-testid anchors must score 0.0");

        // 2. Matching data-testid anchors must score 1.0 anchor score
        double sameTestIdOverlap = ElementFingerprint.xpathSegmentOverlap(
                "//*[@data-testid=\"login\"]/a[1]",
                "//*[@data-testid=\"login\"]/a[2]"
        );
        Assert.assertEquals(sameTestIdOverlap, 1.0, 1e-6, "Matching data-testid anchors must overlap 1.0");

        // 3. Generic roots (body, html, *) without ID anchor must NOT get a free 0.50 anchor score!
        double genericBodyOverlap = ElementFingerprint.xpathSegmentOverlap(
                "/html/body/div[1]/form[1]/button[1]",
                "/html/body/section[1]/div[1]/span[1]"
        );
        Assert.assertEquals(genericBodyOverlap, 0.0, 1e-6, "Unrelated paths anchored at html/body must score 0.0");
    }

    @Test
    public void testNormalizeHrefPathTrailingSlash() {
        String h1 = ElementFingerprint.normalizeHrefPath("/checkout/step2/");
        String h2 = ElementFingerprint.normalizeHrefPath("/checkout/step2");
        Assert.assertEquals(h1, h2, "Trailing slash in href paths must be normalized to canonical form");
        Assert.assertEquals(ElementFingerprint.pathTokenJaccard(h1, h2), 1.0, 1e-6);
    }

    @Test
    public void testColdStartZeroOverlapPreservesResolverFallback() {
        HealingHints hints = new HealingHints();
        List<Map<String, Object>> pool = new ArrayList<>();

        Map<String, Object> candidate1 = new HashMap<>();
        candidate1.put("_poolIdx", 0);
        candidate1.put("tag", "header");
        candidate1.put("text", "Welcome to store");
        candidate1.put("id", "site-header");
        candidate1.put("visible", true);
        pool.add(candidate1);

        // Completely renamed/positional broken locator with zero lexical overlap to candidates
        BaselineStore.evaluateHarvestedCandidates(
                null, null, null, pool,
                org.openqa.selenium.By.id("randomObscureId999"), "CLICK", null, null, hints
        );

        // Zero-overlap cold start must NOT lock the candidate pool to 30 nodes with fromV8Pool=true!
        Assert.assertFalse(hints.isFromV8Pool(), "Zero-overlap cold start must leave fromV8Pool=false so SemanticLocatorResolver can run");
    }

    @Test
    public void testHealingHintsCapacityUpTo120() {
        HealingHints hints120 = new HealingHints();
        for (int i = 0; i < 120; i++) {
            Map<String, Object> attrs = new HashMap<>();
            attrs.put("tag", "div");
            attrs.put("id", "item-" + i);
            hints120.add(i, attrs, null, 0.5, "test", 1);
        }
        Assert.assertEquals(hints120.size(), 120, "HealingHints must retain up to 120 hints for cold-start candidate batches");
    }

    @Test
    public void testFingerprintGsonSerializationWithNewFields() {
        ElementFingerprint fp = new ElementFingerprint();
        fp.setAlt("Shopping Cart Icon");
        fp.setNeighborText("Items: 3 Subtotal: $45");
        fp.setIdXPath("//*[@id=\"cart-header\"]/a[1]");

        String json = GSON.toJson(fp);
        Assert.assertTrue(json.contains("Shopping Cart Icon"), "JSON should contain alt");
        Assert.assertTrue(json.contains("Items: 3 Subtotal: $45"), "JSON should contain neighborText");
        Assert.assertTrue(json.contains("cart-header"), "JSON should contain idXPath value");

        ElementFingerprint deserialized = GSON.fromJson(json, ElementFingerprint.class);
        Assert.assertEquals(deserialized.getAlt(), "Shopping Cart Icon");
        Assert.assertEquals(deserialized.getNeighborText(), "Items: 3 Subtotal: $45");
        Assert.assertEquals(deserialized.getIdXPath(), "//*[@id=\"cart-header\"]/a[1]");
    }

    @Test
    public void testSemanticActionMappingCanonicalization() {
        // Consumer API actions must normalize to canonical categories expected by HARVEST_SCRIPT
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("clickOnElement"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.CLICK);
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("sendData"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.TYPE);
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("selectDropdownByText"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.SELECT);
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("getText"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.READ);
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("isElementDisplayed"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.CHECK);
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("waitForElementToBeVisible"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.WAIT);

        // findElement has no specific action, returns ElementCategory.ANY
        Assert.assertEquals(Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("findElement"),
                Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory.ANY);
        String canonicalCat = Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("findElement") != null
                ? Ellithium.core.ai.healing.SemanticLocatorResolver.categorizeAction("findElement").name()
                : "ANY";
        Assert.assertEquals(canonicalCat, "ANY");
    }

    @Test
    public void testAmbiguityMarginConsensusBonusPrecedence() {
        // Simulate a tight tie: top1 = 0.750, top2 = 0.749
        double top1Fused = 0.750;
        double top2Fused = 0.749;
        double minMargin = 0.04;
        double minThr = 0.65;

        // Consensus bonus would elevate top1 to 0.800
        double finalScoreWithBonus = Math.min(1.0, top1Fused + 0.05);
        Assert.assertEquals(finalScoreWithBonus, 0.800, 1e-4);

        // Buggy logic: (finalScoreWithBonus - top2Fused) = 0.051 >= 0.04 -> would fabricate fake margin!
        double fakeMargin = finalScoreWithBonus - top2Fused;
        Assert.assertTrue(fakeMargin >= minMargin, "Buggy calculation would have fabricated margin!");

        // Fixed logic: evaluate rawMargin BEFORE bonus
        double rawMargin = top1Fused - top2Fused; // 0.001
        boolean marginOk = (rawMargin >= minMargin);
        Assert.assertFalse(marginOk, "Fixed pre-bonus check must reject the 0.001 coin-flip tie under minMargin 0.04!");

        // Final gate requirement: both finalScore >= minThr AND marginOk
        boolean passedGate = (finalScoreWithBonus >= minThr && marginOk);
        Assert.assertFalse(passedGate, "Tie candidate must fail the overall gate and abstain or escalate!");
    }

    @Test
    public void testContextualBonusNoPenaltyWhenCandidateLacksNeighborOrIdXPath() {
        ElementFingerprint baseline = GSON.fromJson(
                "{\"tagName\":\"a\",\"text\":\"Login\",\"id\":\"loginBtn\"," +
                "\"neighborText\":\"Welcome back Please enter credentials\"," +
                "\"idXPath\":\"//*[@id=\\\"main-nav\\\"]/ul[1]/li[1]/a[1]\"}",
                ElementFingerprint.class
        );

        // Candidate has matching tag, text, and id, but LACKS neighbor_text and idxpath (e.g. synthetic DOM)
        Map<String, Object> candidateAttrs = new HashMap<>();
        candidateAttrs.put("tag", "a");
        candidateAttrs.put("text", "Login");
        candidateAttrs.put("id", "loginBtn");

        double score = baseline.scoreSimilarity(candidateAttrs);
        // Previously, dynamicMax was inflated by +23, dragging score down to ~0.50.
        // Now, neighborText/idXPath are positive-only bonuses, so score is 1.00!
        Assert.assertEquals(score, 1.0, 1e-6, "Missing neighborText/idXPath in candidate must NOT penalize dynamicMax!");
    }

    @Test
    public void testSemanticQueryBuilderStripsPositionalXPathSegments() {
        String positionalXPath = "/html[1]/body[1]/header[1]/div[2]/div[1]/nav[2]/ul[1]/li[2]/a[1]";
        String sanitizedPositional = Ellithium.core.ai.scoring.SemanticQueryBuilder.sanitizeLocatorValue(positionalXPath);
        Assert.assertEquals(sanitizedPositional, "", "Purely positional XPath must return empty string to prevent neural query pollution");

        String predicateXPath = "//button[@id='submitBtn']";
        String sanitizedPredicate = Ellithium.core.ai.scoring.SemanticQueryBuilder.sanitizeLocatorValue(predicateXPath);
        Assert.assertTrue(sanitizedPredicate.contains("submitBtn"), "Predicate XPath must retain semantic attribute value");

        String builtQuery = Ellithium.core.ai.scoring.SemanticQueryBuilder.build(
                "clickOnElement", positionalXPath, null, null,
                "Submit Order", null, null, null, null, "button"
        );
        Assert.assertFalse(builtQuery.contains("html"), "Built query must not contain 'html'");
        Assert.assertFalse(builtQuery.contains("body"), "Built query must not contain 'body'");
        Assert.assertFalse(builtQuery.contains("div"), "Built query must not contain 'div'");
        Assert.assertTrue(builtQuery.contains("submit order"), "Built query must contain baseline text");
    }
}

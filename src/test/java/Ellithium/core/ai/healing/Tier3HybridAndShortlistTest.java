package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.Utilities.ai.LLMProvider;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.ai.sanitizers.AccessibilityTreeExtractor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Unit tests verifying Bug #1 (Tier 2 shortlist hints propagation),
 * Bug #2 (AX tree landmark & candidate-preserving structural pruning),
 * and Bug #3 (compatible tag swaps, grounded [idx] resolution, and recovery fallback).
 */
public class Tier3HybridAndShortlistTest {

    @AfterMethod
    public void cleanupState() {
        AISelfHealer.cleanup();
        AIConfigLoader.setTier3FallbackToTier2Top1(false);
    }



    @Test
    public void accessibilityTreePruningPreservesLandmarksAndLateTier2CandidateRegion() {
        StringBuilder oversizedTree = new StringBuilder();
        oversizedTree.append("PAGE: https://shop.example.com/checkout\nTITLE: Checkout\n--- ACCESSIBILITY TREE ---\n");
        oversizedTree.append("[banner]\n  [link] \"Home\"\n[navigation]\n  [link] \"Deals\"\n");
        for (int i = 0; i < 160; i++) {
            oversizedTree.append("  [listitem] \"Filler Promo Banner Entry Number ").append(i)
                    .append(" Extra Padding Description Text Here\"\n");
        }
        oversizedTree.append("[main]\n  [heading] \"Order Review\"\n");
        oversizedTree.append("  [button] \"Place Final Order\" id=\"order-confirm-btn\" class=\"cta-confirm\"\n");
        oversizedTree.append("[contentinfo]\n  [link] \"Terms\"\n");

        Assert.assertTrue(oversizedTree.length() > 8000, "Fixture must exceed 8KB cap");

        HealingHints hints = new HealingHints();
        hints.setTier2TopCandidates(List.of(new HealingHints.Tier2Candidate(
                1, 7, "button", "By.id: order-confirm-btn",
                "Place Final Order", "order-confirm-btn", "", "",
                "", "cta-confirm", "main", 0.72, 0.79, 0.77, Map.of())));

        interface JsDriver extends WebDriver, JavascriptExecutor {}
        JsDriver driver = Mockito.mock(JsDriver.class);
        Mockito.when(driver.executeScript(Mockito.anyString())).thenReturn(oversizedTree.toString());

        String pruned = AccessibilityTreeExtractor.extractTree(driver, hints);
        Assert.assertNotNull(pruned);
        Assert.assertTrue(pruned.length() <= 8120, "Pruned tree must stay within AX cap bounds");
        Assert.assertTrue(pruned.contains("[banner]"), "Landmarks must be retained");
        Assert.assertTrue(pruned.contains("[navigation]"), "Landmarks must be retained");
        Assert.assertTrue(pruned.contains("[main]"), "Main landmark must be retained");
        Assert.assertTrue(pruned.contains("order-confirm-btn"),
                "Late Tier 2 finalist at >8KB offset must survive structural pruning");
    }

    @Test
    public void responseParserExtractsGroundedCandidateIndexAndExpression() {
        String json = "{\"candidates\": ["
                + "{\"candidate_index\": 2, \"confidence\": 0.93, \"reasoning\": \"Matches label\"},"
                + "{\"locator\": \"[3]\", \"confidence\": 0.85, \"reasoning\": \"Fallback index\"}"
                + "]}";
        List<HealingResult> parsed = HealingResponseParser.parseMultiCandidateResponse(json);
        Assert.assertEquals(parsed.size(), 2);
        Assert.assertEquals(parsed.get(0).getCandidateIndex(), 2);
        Assert.assertTrue(parsed.get(0).hasCandidateIndex());
        Assert.assertEquals(parsed.get(1).getCandidateIndex(), 3);
    }

    @Test
    public void semanticTagCompatibilityAllowsInteractiveSwapsAndBlocksCrossControlTypes() {
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("a", "button"));
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("button", "span"));
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("a", "svg"));
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("select", "div"));
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("select", "input"));
        Assert.assertTrue(AISelfHealer.areTagsSemanticallyCompatible("input", "button"));
        Assert.assertFalse(AISelfHealer.areTagsSemanticallyCompatible("select", "a"));
        Assert.assertFalse(AISelfHealer.areTagsSemanticallyCompatible("form", "button"));
        Assert.assertFalse(AISelfHealer.areTagsSemanticallyCompatible("textarea", "button"));
        Assert.assertFalse(AISelfHealer.areTagsSemanticallyCompatible("input", "h1"));
        Assert.assertFalse(AISelfHealer.areTagsSemanticallyCompatible("input", "img"));
    }

    private static final String SELECT_1 = "{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}";

    /** A one-candidate Tier-3 shortlist holding the element the given locator finds (no pooled node). */
    private static HealingHints shortlistOf(String locatorHint) {
        HealingHints h = new HealingHints();
        h.setTier2TopCandidates(List.of(new HealingHints.Tier2Candidate(
                1, -1, "", locatorHint, "", "", "", "", "", "", "", 0.30, 0.55, 0.46, Map.of())));
        return h;
    }

    private static LLMProvider stubProvider(String response) {
        return new LLMProvider() {
            @Override
            public String ask(String prompt) {
                return response;
            }

            @Override
            public String getModelName() {
                return "mock-stub";
            }
        };
    }

    @Test
    public void attemptHealAcceptsHighConfidenceCompatibleTagSwapAndGroundedIndex() {
        WebDriver driver = Mockito.mock(WebDriver.class);
        WebElement healedEl = Mockito.mock(WebElement.class);
        By broken = By.id("broken-nav-cta-swap");
        By expectedBy = By.id("new-cta-button");

        Mockito.when(healedEl.getTagName()).thenReturn("button");
        Mockito.when(driver.findElement(expectedBy)).thenReturn(healedEl);

        ElementFingerprint baseline = Mockito.mock(ElementFingerprint.class);
        Mockito.when(baseline.getTagName()).thenReturn("a");
        Mockito.when(baseline.scoreSimilarity(healedEl)).thenReturn(0.75);

        HealingHints hints = new HealingHints();
        hints.setTier2TopCandidates(List.of(
                new HealingHints.Tier2Candidate(1, -1, "span", "By.id: wrong-span",
                        "Other", "wrong-span", "", "", "", "", "nav", 0.60, 0.70, 0.66, Map.of()),
                new HealingHints.Tier2Candidate(2, -1, "button", "By.id: new-cta-button",
                        "Shop Now", "new-cta-button", "", "", "", "", "main", 0.75, 0.78, 0.77, Map.of())
        ));

        LLMProvider provider = stubProvider("{\"candidates\": [{\"candidate_index\": 2, \"confidence\": 0.92, \"reasoning\": \"Matched anchor refactored to button\"}]}");
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.85);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.40);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);

            bs.when(() -> BaselineStore.getBaseline(driver, broken)).thenReturn(baseline);

            WebElement res = AISelfHealer.attemptHeal(driver, broken, null, hints);
            Assert.assertNotNull(res, "Grounded [2] + high-conf a->button swap must heal");
            Assert.assertEquals(AISelfHealer.getLastHealConfidence(), 0.92, 0.001);

            // Low-confidence tag swap (< 0.85 confidence threshold) must still be rejected
            By lowConfBroken = By.id("broken-low-conf-tag-swap");
            AISelfHealer.initializeForThread(stubProvider(
                    "{\"candidates\": [{\"candidate_index\": 2, \"confidence\": 0.72, \"reasoning\": \"Uncertain swap\"}]}"),
                    HealingStrategy.HEAL_AND_CONTINUE);
            bs.when(() -> BaselineStore.getBaseline(driver, lowConfBroken)).thenReturn(baseline);
            WebElement rejected = AISelfHealer.attemptHeal(driver, lowConfBroken, new StackTraceElement[0], hints);
            Assert.assertNull(rejected, "Low-confidence tag swap below threshold must be rejected");
        }
    }

    @Test
    public void tier3RespectsFailClosedVsRecoveryFallbackToTier2Top1() {
        WebDriver driver = Mockito.mock(WebDriver.class);
        WebElement top1El = Mockito.mock(WebElement.class);
        By brokenFailClosed = By.id("broken-ci-fail-closed");
        By brokenRecovery = By.id("broken-local-recovery");
        By top1By = By.id("tier2-top1-target");

        Mockito.when(top1El.getTagName()).thenReturn("button");
        Mockito.when(driver.findElement(top1By)).thenReturn(top1El);
        Mockito.when(driver.findElement(brokenFailClosed)).thenThrow(new NoSuchElementException("missing"));
        Mockito.when(driver.findElement(brokenRecovery)).thenThrow(new NoSuchElementException("missing"));

        ElementFingerprint baseline = Mockito.mock(ElementFingerprint.class);
        Mockito.when(baseline.getTagName()).thenReturn("a");

        HealingHints hints = new HealingHints();
        hints.setTier2TopCandidates(List.of(
                new HealingHints.Tier2Candidate(1, -1, "button", "By.id: tier2-top1-target",
                        "Continue", "tier2-top1-target", "", "", "", "", "main", 0.72, 0.78, 0.76, Map.of())
        ));

        LLMProvider emptyProvider = stubProvider("{\"candidates\": []}");
        AISelfHealer.initializeForThread(emptyProvider, HealingStrategy.HEAL_AND_CONTINUE);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.85);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.40);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(true);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(Mockito.eq(driver), Mockito.any())).thenReturn(baseline);

            // Fail-Closed CI Safety Mode (default false) -> must return null
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            WebElement ciResult = AISelfHealer.attemptHeal(driver, brokenFailClosed, null, hints);
            Assert.assertNull(ciResult, "Strict Fail-Closed CI mode must NOT auto-accept Tier 2 Top-1");

            // Explicit LLM abstention ({"candidates": []}) must STAY null even in Recovery Mode
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(true);
            WebElement explicitAbstentionResult = AISelfHealer.attemptHeal(driver, brokenRecovery, null, hints);
            Assert.assertNull(explicitAbstentionResult,
                    "Recovery mode must respect explicit LLM abstention and NOT click unrelated Tier 2 Top-1");

            // Recovery Mode MUST fall back to verified Tier 2 Top-1 on LLM transport/empty/timeout failure
            By brokenTimeout = By.id("broken-llm-timeout-recovery");
            AISelfHealer.initializeForThread(stubProvider(""), HealingStrategy.HEAL_AND_CONTINUE);
            WebElement timeoutRecovery = AISelfHealer.attemptHeal(driver, brokenTimeout, null, hints);
            Assert.assertNotNull(timeoutRecovery, "Recovery mode must recover Tier 2 Top-1 on empty/timeout LLM response");
            Assert.assertEquals(AISelfHealer.getLastHealConfidence(), 0.76, 0.001);

            // Recovery Mode must reject low-score (< 0.40) Tier 2 Top-1 candidates even on timeout
            HealingHints weakHints = new HealingHints();
            weakHints.setTier2TopCandidates(List.of(
                    new HealingHints.Tier2Candidate(1, -1, "button", "By.id: tier2-top1-target",
                            "Continue", "tier2-top1-target", "", "", "", "", "main", 0.15, 0.25, 0.22, Map.of())
            ));
            By brokenWeakTimeout = By.id("broken-llm-timeout-weak");
            WebElement weakRecovery = AISelfHealer.attemptHeal(driver, brokenWeakTimeout, null, weakHints);
            Assert.assertNull(weakRecovery, "Recovery fallback must enforce minimum 0.40 score floor");
        }
    }

    @Test
    public void shortlistResolutionOverwritesHallucinatedLocatorAndHandlesBracketIndexAndCompactLocators() {
        List<HealingResult> parsedBracket = HealingResponseParser.parseMultiCandidateResponse(
                "{\"candidates\": [{\"candidate_index\": \"[2]\", \"locator\": \"By.cssSelector(\\\"#hallucinated-bad\\\")\", \"confidence\": 0.91, \"reasoning\": \"Shortlist 2\"}]}");
        Assert.assertEquals(parsedBracket.size(), 1);
        Assert.assertEquals(parsedBracket.get(0).getCandidateIndex(), 2);

        By dataTestBy = HealingHints.compactLocatorFromAttrs(Map.of("tag", "button", "data-test", "buy-now"));
        Assert.assertEquals(dataTestBy, By.cssSelector("[data-test='buy-now']"));

        String longHref = "https://shop.example.com/category/electronics/laptops/ultrabooks/2026-edition/filter-sorted-by-price-ascending-page-two";
        By hrefBy = HealingHints.compactLocatorFromAttrs(Map.of("tag", "a", "href", longHref));
        Assert.assertNotNull(hrefBy);
        Assert.assertFalse(hrefBy.toString().contains("..."), "Selector href must never contain ellipsis literal");

        WebDriver driver = Mockito.mock(WebDriver.class);
        WebElement healedEl = Mockito.mock(WebElement.class);
        By badBy = By.cssSelector("#hallucinated-bad");
        By goodBy = By.id("real-shortlist-two");
        By broken = By.id("broken-shortlist-overwrite");

        Mockito.when(healedEl.getTagName()).thenReturn("button");
        Mockito.when(driver.findElement(badBy)).thenThrow(new NoSuchElementException("hallucinated"));
        Mockito.when(driver.findElement(goodBy)).thenReturn(healedEl);

        ElementFingerprint baseline = Mockito.mock(ElementFingerprint.class);
        Mockito.when(baseline.getTagName()).thenReturn("button");
        Mockito.when(baseline.scoreSimilarity(healedEl)).thenReturn(0.82);

        HealingHints hints = new HealingHints();
        hints.setTier2TopCandidates(List.of(
                new HealingHints.Tier2Candidate(1, -1, "a", "By.id: wrong-one",
                        "Other", "wrong-one", "", "", "", "", "nav", 0.50, 0.55, 0.53, Map.of()),
                new HealingHints.Tier2Candidate(2, -1, "button", "By.id: real-shortlist-two",
                        "Checkout", "real-shortlist-two", "", "", "", "", "main", 0.80, 0.82, 0.81, Map.of())
        ));
        Assert.assertEquals(hints.size(), 2, "HealingHints.size() must reflect tier2TopCandidates when shortlist empty");

        LLMProvider provider = stubProvider(
                "{\"candidates\": [{\"candidate_index\": 2, \"locator\": \"By.cssSelector(\\\"#hallucinated-bad\\\")\", \"confidence\": 0.91, \"reasoning\": \"Picked [2]\"}]}");
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.80);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.40);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(driver, broken)).thenReturn(baseline);
            bs.when(() -> BaselineStore.getBaseline(Mockito.anyString())).thenReturn(baseline);   // warm: the cache keeps this heal

            WebElement res = AISelfHealer.attemptHeal(driver, broken, null, hints);
            Assert.assertNotNull(res);
            By cached = AISelfHealer.getCachedHealedLocator(driver, broken);
            Assert.assertEquals(cached, goodBy,
                    "Shortlist resolution must overwrite hallucinated locator in cache: " + cached);
            Assert.assertFalse(String.valueOf(cached).contains("hallucinated-bad"),
                    "Hallucinated locator must NEVER be cached when shortlist rescued element: " + cached);
        }
    }

    @Test
    public void compactLocatorFromAttrsAndTier3RejectBareTagNameFallback() {
        Assert.assertNull(HealingHints.compactLocatorFromAttrs(Map.of("tag", "a")),
                "Bare textless <a> without stable locator attributes must return null instead of non-unique By.tagName");
        Assert.assertNull(HealingHints.compactLocatorFromAttrs(Map.of("tag", "span", "class", "md:flex")),
                "CSS-unsafe tag+class must return null rather than falling back to bare By.tagName");

        WebDriver driver = Mockito.mock(WebDriver.class);
        WebElement anchorEl = Mockito.mock(WebElement.class);
        Mockito.when(anchorEl.getTagName()).thenReturn("a");
        Mockito.when(driver.findElement(By.tagName("a"))).thenReturn(anchorEl);

        ElementFingerprint baseline = Mockito.mock(ElementFingerprint.class);
        Mockito.when(baseline.getTagName()).thenReturn("a");
        Mockito.when(baseline.scoreSimilarity(anchorEl)).thenReturn(0.85);

        By broken = By.id("nav-promo-link");
        LLMProvider provider = stubProvider("{\"candidates\": [{\"locator\": \"By.tagName(\\\"a\\\")\", \"confidence\": 0.96, \"reasoning\": \"First anchor\"}]}");
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.35);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.10);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(driver, broken)).thenReturn(baseline);

            Assert.assertNull(AISelfHealer.attemptHeal(driver, broken, null, new HealingHints()),
                    "Tier 3 must reject non-unique bare By.tagName(\"a\") candidates");
        }
    }

    @Test
    public void tier3BaselineMatchFloorBypassAtHighConfidence_respectsSemanticVetoes() {
        WebDriver driver = Mockito.mock(WebDriver.class);
        By broken = By.id("newsletterEmailInput");
        By expectedBy = By.id("footerEmailField");
        WebElement emailEl = Mockito.mock(WebElement.class);
        Mockito.when(emailEl.getTagName()).thenReturn("input");
        Mockito.when(emailEl.getAttribute("type")).thenReturn("email");
        Mockito.when(emailEl.getAttribute("placeholder")).thenReturn("Enter Email Address");
        Mockito.when(driver.findElement(expectedBy)).thenReturn(emailEl);

        ElementFingerprint realBaseline = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"input\",\"id\":\"newsletterEmailInput\",\"type\":\"email\",\"landmark\":\"contentinfo\",\"formId\":\"newsletter-form\",\"text\":\"\"}",
                ElementFingerprint.class);
        ElementFingerprint spyBaseline = Mockito.spy(realBaseline);
        Mockito.when(spyBaseline.scoreSimilarity(emailEl)).thenReturn(0.27);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.35);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.40);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(driver, broken)).thenReturn(spyBaseline);

            // 1) High-confidence (0.98) valid rewrite bypasses 0.27 < 0.40 attribute floor when no contradiction exists
            AISelfHealer.initializeForThread(
                    stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}"),
                    HealingStrategy.HEAL_AND_CONTINUE);
            Assert.assertSame(AISelfHealer.attemptHeal(driver, broken, null, shortlistOf("By.id: footerEmailField")), emailEl,
                    "High-confidence valid rewrite with 0.27 symbolic overlap must NOT be killed by attribute floor");

            // 2) A shortlist SELECT across landmarks (navigation -> contentinfo) is kept: the landmark heuristic alone does not veto it
            AISelfHealer.cleanup();
            By wrongLandmarkBy = By.id("nav-footer-item");
            WebElement wrongLmEl = Mockito.mock(WebElement.class);
            Mockito.when(wrongLmEl.getTagName()).thenReturn("a");
            Mockito.when(driver.findElement(wrongLandmarkBy)).thenReturn(wrongLmEl);
            ElementFingerprint navBaseline = new com.google.gson.Gson().fromJson(
                    "{\"tagName\":\"a\",\"id\":\"top-nav-item\",\"landmark\":\"navigation\",\"text\":\"Track\"}",
                    ElementFingerprint.class);
            ElementFingerprint spyNav = Mockito.spy(navBaseline);
            Mockito.when(spyNav.scoreSimilarity(wrongLmEl)).thenReturn(0.30);
            bs.when(() -> BaselineStore.getBaseline(driver, By.id("top-nav-item"))).thenReturn(spyNav);

            HealingHints lmHints = new HealingHints();
            lmHints.setTier2TopCandidates(List.of(new HealingHints.Tier2Candidate(
                    1, -1, "a", "By.id: nav-footer-item", "0", "nav-footer-item", "", "", "", "", "contentinfo",
                    0.30, 0.55, 0.46, Map.of("tag", "a", "id", "nav-footer-item", "landmark", "contentinfo"))));
            AISelfHealer.initializeForThread(
                    stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}"),
                    HealingStrategy.HEAL_AND_CONTINUE);
            Assert.assertSame(AISelfHealer.attemptHeal(driver, By.id("top-nav-item"), null, lmHints), wrongLmEl,
                    "a shortlist SELECT is not blocked by the opposing-landmark heuristic alone (every other veto still applies)");

            // 3) Numeric ID contradiction MUST be vetoed even at 0.98 confidence
            AISelfHealer.cleanup();
            By ordBroken = By.id("ord-1042");
            By ord1043By = By.id("ord-1043");
            WebElement ord1043El = Mockito.mock(WebElement.class);
            Mockito.when(ord1043El.getTagName()).thenReturn("button");
            Mockito.when(ord1043El.getText()).thenReturn("Order #1043");
            Mockito.when(driver.findElement(ord1043By)).thenReturn(ord1043El);
            ElementFingerprint ordBase = new com.google.gson.Gson().fromJson(
                    "{\"tagName\":\"button\",\"id\":\"ord-1042\",\"text\":\"Order #1042\"}",
                    ElementFingerprint.class);
            bs.when(() -> BaselineStore.getBaseline(driver, ordBroken)).thenReturn(ordBase);
            AISelfHealer.initializeForThread(
                    stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}"),
                    HealingStrategy.HEAL_AND_CONTINUE);
            Assert.assertNull(AISelfHealer.attemptHeal(driver, ordBroken, null, shortlistOf("By.id: ord-1043")),
                    "Numeric contradiction (Order #1042 vs #1043) MUST be vetoed even at 0.98 confidence");

            // 4) Recycled dynamic framework ID (ember102 / :r0:) with contradicting label MUST be vetoed even at 0.88 conf
            AISelfHealer.cleanup();
            By recycledBroken = By.xpath("//*[@id='ember102' and normalize-space()='Download Invoice']");
            By recycledBy = By.id("ember102");
            WebElement recycledEl = Mockito.mock(WebElement.class);
            Mockito.when(recycledEl.getTagName()).thenReturn("button");
            Mockito.when(recycledEl.getAttribute("id")).thenReturn("ember102");
            Mockito.when(recycledEl.getText()).thenReturn("Delete Workspace");
            Mockito.when(driver.findElement(recycledBy)).thenReturn(recycledEl);
            ElementFingerprint recycledBase = new com.google.gson.Gson().fromJson(
                    "{\"tagName\":\"button\",\"id\":\"ember102\",\"text\":\"Download Invoice\"}",
                    ElementFingerprint.class);
            bs.when(() -> BaselineStore.getBaseline(driver, recycledBroken)).thenReturn(recycledBase);
            AISelfHealer.initializeForThread(
                    stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}"),
                    HealingStrategy.HEAL_AND_CONTINUE);
            Assert.assertNull(AISelfHealer.attemptHeal(driver, recycledBroken, null, shortlistOf("By.id: ember102")),
                    "Recycled auto-generated ID changing 'Download Invoice' -> 'Delete Workspace' MUST be vetoed");
        }
    }

    @Test
    public void hardNegativeStore_diskIsolationFlagPreventsReadingAndWritingDisk() {
        String prev = System.getProperty(Ellithium.core.ai.HardNegativeStore.DISABLE_DISK_PROPERTY);
        try {
            System.setProperty(Ellithium.core.ai.HardNegativeStore.DISABLE_DISK_PROPERTY, "true");
            Ellithium.core.ai.HardNegativeStore.clear();
            Ellithium.core.ai.HardNegativeStore.record("t1", 2, "By.id: old", "By.id: bad", 0.55, "CLICK");
            Ellithium.core.ai.HardNegativeStore.flush();
            Assert.assertFalse(java.nio.file.Files.exists(
                    java.nio.file.Paths.get(Ellithium.core.ai.HardNegativeStore.OUTPUT_FILE)),
                    "Disk-disabled HardNegativeStore must not write Test-Output/hard-negatives.json");
        } finally {
            Ellithium.core.ai.HardNegativeStore.clear();
            if (prev == null) {
                System.clearProperty(Ellithium.core.ai.HardNegativeStore.DISABLE_DISK_PROPERTY);
            } else {
                System.setProperty(Ellithium.core.ai.HardNegativeStore.DISABLE_DISK_PROPERTY, prev);
            }
        }
    }

    @Test
    public void opposingActionPairs_vetoesArchiveVsPublish() {
        Assert.assertTrue(ElementFingerprint.hasOpposingActionPair("Archive Draft", "Publish Live"),
                "Archive Draft vs Publish Live must trigger opposing-action safety veto");
        Assert.assertFalse(ElementFingerprint.hasOpposingActionPair("Publish Report", "Publish Summary"),
                "Non-opposing Publish rename must not falsely trigger opposing-action veto");
    }

    @Test
    public void tier3Safety_rejectsAmbiguousRepeatedGridCellWithContradictoryLabel() {
        interface JsDriver extends WebDriver, JavascriptExecutor {}
        JsDriver driver = Mockito.mock(JsDriver.class);
        WebElement cell2 = Mockito.mock(WebElement.class);
        By broken = By.id("cell-target");
        By llmBy = By.id("c2");

        Mockito.when(cell2.getTagName()).thenReturn("div");
        Mockito.when(cell2.getText()).thenReturn("Beta Invoice");
        Mockito.when(cell2.getAttribute("id")).thenReturn("c2");
        Mockito.when(cell2.getAttribute("class")).thenReturn("grid-cell MuiSvgIcon-root");
        Mockito.when(cell2.getAttribute("role")).thenReturn("button");
        Mockito.when(cell2.isDisplayed()).thenReturn(true);
        Mockito.when(driver.findElement(broken)).thenThrow(new NoSuchElementException("missing"));
        Mockito.when(driver.findElements(llmBy)).thenReturn(List.of(cell2));
        Mockito.when(driver.findElement(llmBy)).thenReturn(cell2);
        Mockito.when(driver.executeScript(Mockito.anyString(), Mockito.any())).thenAnswer(inv -> {
            String script = inv.getArgument(0, String.class);
            if (script != null && script.contains("parentElement")) {
                return Map.of(
                        "tag", "div",
                        "cls", "grid-cell MuiSvgIcon-root",
                        "elRole", "button",
                        "pId", "grid",
                        "pCls", "",
                        "pRole", "",
                        "sibs", List.of("Gamma Invoice", "Delta Invoice", "Epsilon Invoice")
                );
            }
            return Map.of(
                    "tag", "div",
                    "id", "c2",
                    "class", "grid-cell MuiSvgIcon-root",
                    "role", "button",
                    "text", "Beta Invoice"
            );
        });

        ElementFingerprint baseline = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"div\",\"id\":\"cell-target\",\"className\":\"grid-cell MuiSvgIcon-root\",\"text\":\"Alpha Invoice\"}",
                ElementFingerprint.class);
        Assert.assertTrue(ElementFingerprint.hasZeroTextSimilarityOnLabeledPair(
                baseline, Map.of("text", "Beta Invoice")));
        Assert.assertTrue(ElementFingerprint.isRepeatedTemplateSeriesContradiction(
                "Alpha Invoice", "Beta Invoice", List.of("Gamma Invoice", "Delta Invoice", "Epsilon Invoice")));

        LLMProvider provider = stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}");
        AISelfHealer.initialize(provider, HealingStrategy.HEAL_AND_CONTINUE, 0.35);
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);
        Ellithium.core.ai.HealingTelemetryStore.clear();

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.35);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.10);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(true);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(Mockito.eq(driver), Mockito.any())).thenReturn(baseline);

            WebElement result = AISelfHealer.attemptHeal(driver, broken, null, shortlistOf("By.id: c2"));
            Assert.assertNull(result, "Tier 3 must veto ambiguous repeated grid cell even at conf=0.95");
            var recs = Ellithium.core.ai.HealingTelemetryStore.getAllRecords();
            Assert.assertFalse(recs.isEmpty(), "Telemetry should record Tier-3 rejection reason");
            Assert.assertEquals(recs.get(recs.size() - 1).path, "hard-veto-ambiguous-sibling-item");
        }
    }

    @Test
    public void tier3Safety_allowsGenuineButtonSynonymWithToolbarSiblings() {
        interface JsDriver extends WebDriver, JavascriptExecutor {}
        JsDriver driver = Mockito.mock(JsDriver.class);
        WebElement clearBtn = Mockito.mock(WebElement.class);
        By broken = By.id("btn-reset");
        By llmBy = By.id("btn-clear");

        Mockito.when(clearBtn.getTagName()).thenReturn("button");
        Mockito.when(clearBtn.getText()).thenReturn("Clear");
        Mockito.when(clearBtn.getAttribute("id")).thenReturn("btn-clear");
        Mockito.when(clearBtn.getAttribute("class")).thenReturn("btn");
        Mockito.when(clearBtn.isDisplayed()).thenReturn(true);
        Mockito.when(driver.findElement(broken)).thenThrow(new NoSuchElementException("missing"));
        Mockito.when(driver.findElements(llmBy)).thenReturn(List.of(clearBtn));
        Mockito.when(driver.findElement(llmBy)).thenReturn(clearBtn);
        Mockito.when(driver.executeScript(Mockito.anyString(), Mockito.any())).thenAnswer(inv -> {
            String script = inv.getArgument(0, String.class);
            if (script != null && script.contains("parentElement")) {
                return Map.of(
                        "tag", "button",
                        "cls", "btn",
                        "elRole", "",
                        "pId", "actions",
                        "pCls", "toolbar",
                        "pRole", "",
                        "sibs", List.of("Save", "Help", "Cancel")
                );
            }
            return Map.of(
                    "tag", "button",
                    "id", "btn-clear",
                    "class", "btn",
                    "text", "Clear"
            );
        });

        ElementFingerprint baseline = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"button\",\"id\":\"btn-reset\",\"className\":\"btn\",\"text\":\"Reset\"}",
                ElementFingerprint.class);

        LLMProvider provider = stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}");
        AISelfHealer.initialize(provider, HealingStrategy.HEAL_AND_CONTINUE, 0.35);
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.35);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.10);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(true);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(Mockito.eq(driver), Mockito.any())).thenReturn(baseline);

            WebElement result = AISelfHealer.attemptHeal(driver, broken, null, shortlistOf("By.id: btn-clear"));
            Assert.assertNotNull(result, "Genuine single-button synonym rename (Reset -> Clear) must NOT trigger sibling grid-cell veto");
        }
    }

    @Test
    public void incompatibleInputType_vetoesPasswordToEmailSubstitution() {
        ElementFingerprint pwd = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"input\",\"type\":\"password\",\"id\":\"pwd\"}",
                ElementFingerprint.class);
        Assert.assertTrue(ElementFingerprint.hasIncompatibleInputTypeContradiction(
                pwd, Map.of("tag", "input", "type", "email", "id", "email")),
                "password -> email must be vetoed as security-critical input type contradiction");
        Assert.assertTrue(ElementFingerprint.hasIncompatibleInputTypeContradiction(
                pwd, Map.of("tag", "input", "id", "username")),
                "password -> default text input must be vetoed");

        ElementFingerprint genericText = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"input\",\"type\":\"text\",\"id\":\"newsletter\"}",
                ElementFingerprint.class);
        Assert.assertFalse(ElementFingerprint.hasIncompatibleInputTypeContradiction(
                genericText, Map.of("tag", "input", "type", "email", "id", "footerEmailField")),
                "Generic text -> email evolution must remain allowed");
        Assert.assertFalse(ElementFingerprint.hasIncompatibleInputTypeContradiction(
                genericText, Map.of("tag", "input", "type", "search", "id", "q")),
                "Generic text -> search evolution must remain allowed");
    }

    @Test
    public void tier3Safety_rejectsOpposingGridRowOrColumnAtHighConfidence() {
        interface JsDriver extends WebDriver, JavascriptExecutor {}
        JsDriver driver = Mockito.mock(JsDriver.class);
        WebElement wrongRowCell = Mockito.mock(WebElement.class);
        By broken = By.cssSelector("[style='top:0px'] > .cell-val");
        By llmBy = By.cssSelector("div.row-0-cell");

        Mockito.when(wrongRowCell.getTagName()).thenReturn("div");
        Mockito.when(wrongRowCell.getText()).thenReturn("Beta Invoice");
        Mockito.when(wrongRowCell.isDisplayed()).thenReturn(true);
        Mockito.when(driver.findElement(broken)).thenThrow(new NoSuchElementException("missing"));
        Mockito.when(driver.findElements(llmBy)).thenReturn(List.of(wrongRowCell));
        Mockito.when(driver.findElement(llmBy)).thenReturn(wrongRowCell);
        Mockito.when(driver.executeScript(Mockito.anyString(), Mockito.any())).thenReturn(List.of(Map.of(
                "tag", "div",
                "class", "grid-cell",
                "text", "Beta Invoice",
                "colHeader", "Invoice Name",
                "colIndex", 2,
                "rowKey", "INV-1043 | Beta Invoice"
        )));

        ElementFingerprint baseline = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"div\",\"className\":\"grid-cell\",\"text\":\"Alpha Invoice\","
                        + "\"colHeader\":\"Invoice Name\",\"colIndex\":2,\"rowKey\":\"INV-1042 | Alpha Invoice\"}",
                ElementFingerprint.class);

        LLMProvider provider = stubProvider("{\"decision\":\"SELECT\",\"candidateIndex\":1,\"bestCandidateIndex\":1,\"confidence\":0.95,\"reason\":\"same element\"}");
        AISelfHealer.initialize(provider, HealingStrategy.HEAL_AND_CONTINUE, 0.35);
        AISelfHealer.initializeForThread(provider, HealingStrategy.HEAL_AND_CONTINUE);
        Ellithium.core.ai.HealingTelemetryStore.clear();

        try (MockedStatic<AIConfigLoader> cfg = Mockito.mockStatic(AIConfigLoader.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class)) {
            cfg.when(AIConfigLoader::getHealingStrategy).thenReturn(HealingStrategy.HEAL_AND_CONTINUE);
            cfg.when(AIConfigLoader::getConfidenceThreshold).thenReturn(0.35);
            cfg.when(AIConfigLoader::getTier3BaselineMatchFloor).thenReturn(0.10);
            cfg.when(AIConfigLoader::getLlmMaxRetries).thenReturn(1);
            cfg.when(AIConfigLoader::getLlmHealMaxWaitMs).thenReturn(5000);
            cfg.when(AIConfigLoader::getMaxCandidates).thenReturn(3);
            cfg.when(AIConfigLoader::isCI).thenReturn(true);
            cfg.when(AIConfigLoader::isTier3FallbackToTier2Top1).thenReturn(false);
            cfg.when(AIConfigLoader::isTier3ExecutionTraceIncluded).thenReturn(false);
            bs.when(() -> BaselineStore.getBaseline(Mockito.eq(driver), Mockito.any())).thenReturn(baseline);

            WebElement result = AISelfHealer.attemptHeal(driver, broken, null, shortlistOf("By.cssSelector: div.row-0-cell"));
            Assert.assertNull(result, "Tier 3 must reject high-confidence candidate from opposing grid rowKey");
            var recs = Ellithium.core.ai.HealingTelemetryStore.getAllRecords();
            Assert.assertFalse(recs.isEmpty());
            Assert.assertEquals(recs.get(recs.size() - 1).path, "hard-veto-grid-anchor-contradiction");
        }
    }






}

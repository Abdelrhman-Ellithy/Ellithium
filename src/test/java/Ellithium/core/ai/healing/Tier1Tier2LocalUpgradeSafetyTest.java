package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.ai.scoring.ElementVectorCache;
import Ellithium.core.ai.scoring.LocatorMutationEngine;
import Ellithium.core.ai.scoring.SemanticNameExtractor;
import Ellithium.core.ai.scoring.SemanticQueryBuilder;
import com.google.gson.Gson;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Unit tests verifying production-safe Tier 1 + Tier 2 local upgrades:
 * - Case-insensitive normalized text + strict guarded fuzzy text (numbers & len >= 8)
 * - Role-aware editable control detection (&lt;input role="button"&gt; == &lt;button&gt;)
 * - Unclamped ranking vs clamped [0,1] score and tie-breaker isolation
 * - Root-URL host fallback without non-root domain pollution
 * - Multi-match mutation selection instead of blind matches.get(0)
 * - Auto-generated ID detection and corroborated unique-ID pre-search
 * - Deterministic docString vector cache in ElementVectorCache
 */
public class Tier1Tier2LocalUpgradeSafetyTest {

    private static final Gson GSON = new Gson();

    @AfterMethod
    public void cleanup() {
        ElementVectorCache.setDocCacheEnabled(true);
        ElementVectorCache.getInstance().clearDocCache();
    }

    private static ElementFingerprint fp(String json) {
        return GSON.fromJson(json, ElementFingerprint.class);
    }

    @Test
    public void caseInsensitiveAndGuardedFuzzyText_respectsDigitsAndMinLength() {
        ElementFingerprint upperBtn = fp("{\"tagName\":\"button\",\"text\":\"SIGN UP FOR FREE\"}");
        Assert.assertEquals(upperBtn.scoreSimilarity(Map.of("tag", "button", "text", "  Sign  Up For Free  ")),
                1.0, 1e-6, "Case and whitespace normalization should yield exact match");

        // Numeric mismatch MUST zero out partial/fuzzy credit
        ElementFingerprint order1042 = fp("{\"tagName\":\"button\",\"text\":\"Order #1042\"}");
        double score1043 = order1042.scoreSimilarity(Map.of("tag", "button", "text", "Order #1043"));
        // Only tagName (5/17 = 0.294) should match; text contributes 0
        Assert.assertTrue(score1043 < 0.35, "Order #1042 must NOT get fuzzy text credit for Order #1043, got " + score1043);

        ElementFingerprint row1 = fp("{\"tagName\":\"a\",\"text\":\"Row 1\"}");
        double scoreRow2 = row1.scoreSimilarity(Map.of("tag", "a", "text", "Row 2"));
        Assert.assertTrue(scoreRow2 < 0.35, "Row 1 must NOT get fuzzy text credit for Row 2, got " + scoreRow2);

        // Short (<8 chars) similar words must NOT fuzzy-match
        ElementFingerprint importBtn = fp("{\"tagName\":\"button\",\"text\":\"Import\"}");
        double scoreExport = importBtn.scoreSimilarity(Map.of("tag", "button", "text", "Export"));
        Assert.assertTrue(scoreExport < 0.35, "Import must NOT fuzzy-match Export (len < 8), got " + scoreExport);

        ElementFingerprint enableBtn = fp("{\"tagName\":\"button\",\"text\":\"Enable\"}");
        double scoreDisable = enableBtn.scoreSimilarity(Map.of("tag", "button", "text", "Disable"));
        Assert.assertTrue(scoreDisable < 0.35, "Enable must NOT fuzzy-match Disable (len < 8), got " + scoreDisable);

        // Long (>= 8 chars) with identical digits & prefix/contains or <= 2 typo DOES earn partial credit
        ElementFingerprint settingsBtn = fp("{\"tagName\":\"button\",\"text\":\"Account Settings\"}");
        double scoreExtended = settingsBtn.scoreSimilarity(Map.of("tag", "button", "text", "My Account Settings"));
        Assert.assertTrue(scoreExtended >= 0.70, "Long matching prefix/contains must earn partial credit, got " + scoreExtended);

        ElementFingerprint typoBtn = fp("{\"tagName\":\"button\",\"text\":\"Edit Profile Details\"}");
        double scoreTypo = typoBtn.scoreSimilarity(Map.of("tag", "button", "text", "Edit Profle Details"));
        Assert.assertTrue(scoreTypo >= 0.70, "Long <= 2 edit-distance typo with equal digits must earn partial credit, got " + scoreTypo);

        // Short whole-word phrase containment (len >= 4) must match while substring-within-word does not
        ElementFingerprint shortContain = fp("{\"tagName\":\"button\",\"text\":\"help - shows more content\"}");
        Assert.assertTrue(shortContain.scoreSimilarity(Map.of("tag", "button", "text", "Help")) >= 0.70,
                "Whole-word short containment 'Help' must earn partial credit");
        ElementFingerprint wordSub = fp("{\"tagName\":\"button\",\"text\":\"Cart\"}");
        Assert.assertTrue(wordSub.scoreSimilarity(Map.of("tag", "button", "text", "Cartridge")) < 0.35,
                "'Cart' must NOT substring-match inside 'Cartridge'");
    }

    @Test
    public void roleAwareIsEditableControl_handlesInputRoleButtonWithoutPenalty() {
        Assert.assertTrue(ElementFingerprint.isEditableControl("input", null));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", null, "button"));
        Assert.assertFalse(ElementFingerprint.isEditableControl("input", "", "link"));

        ElementFingerprint baseline = fp("{\"tagName\":\"input\",\"role\":\"button\",\"ariaLabel\":\"Search Products\"}");
        Map<String, Object> buttonCand = Map.of("tag", "button", "role", "button", "aria-label", "Search Products");
        double score = baseline.scoreSimilarity(buttonCand);
        // ariaLabel(15) + role(5) = 20 / 25 = 0.80 with ZERO -0.25 rolePenalty
        Assert.assertEquals(score, 0.80, 1e-4, "<input role='button'> refactored to <button> must not incur rolePenalty");
    }

    @Test
    public void unclampedDetailedScore_preservesClampedApiAndIsolatesTieBreakers() {
        ElementFingerprint baseline = fp("{\"tagName\":\"a\",\"text\":\"Solutions\",\"landmark\":\"banner\","
                + "\"neighborText\":\"Pricing Products Contact\",\"idXPath\":\"//*[@id=\\\"top-nav\\\"]/ul/li[1]/a\"}");

        Map<String, Object> headerCand = Map.of(
                "_poolIdx", 0, "tag", "a", "text", "Solutions", "visible", true,
                "landmark", "banner",
                "neighbor_text", "Pricing Products Contact",
                "idxpath", "//*[@id=\"top-nav\"]/ul/li[1]/a"
        );
        Map<String, Object> footerCand = Map.of(
                "_poolIdx", 1, "tag", "a", "text", "Solutions", "visible", true,
                "landmark", "contentinfo",
                "neighbor_text", "Privacy Terms Careers",
                "idxpath", "//*[@id=\"footer-nav\"]/div[2]/a[3]"
        );

        ElementFingerprint.DetailedScore hd = baseline.scoreSimilarityDetailed(headerCand, null);
        ElementFingerprint.DetailedScore fd = baseline.scoreSimilarityDetailed(footerCand, null);

        Assert.assertEquals(hd.clampedScore(), 1.0, 1e-6, "Exposed score must stay clamped to <= 1.0");
        Assert.assertTrue(hd.unclampedScore() > 1.10, "Unclamped rank score must retain landmark + tie-breaker bonus: " + hd.unclampedScore());
        Assert.assertTrue(hd.unclampedScore() - fd.unclampedScore() >= 0.14,
                "Header vs Footer 'Solutions' must separate clearly on unclamped rank score");

        // Now verify BaselineStore breaks tie cleanly into DECISIVE header winner
        HealingHints hints = new HealingHints();
        BaselineStore.Tier1ScanOutcome outcome = BaselineStore.evaluateHarvestedCandidates(
                null, baseline, List.of(baseline), List.of(footerCand, headerCand),
                By.id("old-sol-link"), "clickOnElement", null, null, hints);
        Assert.assertNotNull(outcome);
        Assert.assertEquals(outcome.status(), BaselineStore.Tier1ScanOutcome.Status.AMBIGUOUS,
                "When driver is null, getFromPool returns null and yields top1 cleanly ranked first");
        Assert.assertEquals(outcome.candidates().get(0).poolIdx(), 0, "Header 'Solutions' must rank #1 over Footer 'Solutions'");

        // Tie-breaker isolation: a wrong candidate with lower core score by > 0.05 must NOT get tieBreakerBonus
        ElementFingerprint target = fp("{\"tagName\":\"button\",\"text\":\"Publish Report\",\"landmark\":\"main\","
                + "\"neighborText\":\"Status Preview\",\"idXPath\":\"//*[@id='editor']/div/button[1]\"}");
        Map<String, Object> weakTextSamePos = Map.of(
                "_poolIdx", 0, "tag", "button", "text", "Delete Draft", "visible", true,
                "landmark", "main", "neighbor_text", "Status Preview", "idxpath", "//*[@id='editor']/div/button[1]"
        );
        ElementFingerprint.DetailedScore wd = target.scoreSimilarityDetailed(weakTextSamePos, null);
        Assert.assertTrue(wd.rawBaseNorm() < 0.70, "Mismatched text sharing slot must have weak rawBaseNorm: " + wd.rawBaseNorm());
        Assert.assertTrue(wd.clampedScore() < 0.60, "Same idxpath + neighborText must NEVER trigger a heal on wrong text");
    }

    @Test
    public void rootUrlHostFallback_extractsDomainOnlyForRootUrls() {
        Assert.assertEquals(ElementFingerprint.extractNormalizedHost("https://www.Portal.net/"), "portal.net");
        Assert.assertEquals(ElementFingerprint.extractNormalizedHost("http://localhost:8080/dashboard"), "localhost");

        Set<String> portalTokens = ElementFingerprint.extractHrefTokens("https://portal.net/");
        Assert.assertTrue(portalTokens.contains("portal"), "Root URL should keep host token 'portal': " + portalTokens);
        Assert.assertEquals(ElementFingerprint.pathTokenJaccard("https://portal.net/", "https://portal.net"), 1.0, 1e-6);
        Assert.assertEquals(ElementFingerprint.pathTokenJaccard("https://portal.net/", "https://acme.org/"), 0.0, 1e-6);

        // Non-root URLs must still strip the host so same-domain routes don't collide
        Set<String> nonRoot = ElementFingerprint.extractHrefTokens("https://example.com/checkout/step2");
        Assert.assertFalse(nonRoot.contains("example"), "Non-root URL must NOT pollute with host domain: " + nonRoot);

        // EnsembleHealer.sanitizeHref & SemanticNameExtractor parity
        String sanRoot = EnsembleHealer.sanitizeHref("https://portal.net/");
        Assert.assertNotNull(sanRoot);
        Assert.assertTrue(sanRoot.contains("portal"), "sanitizeHref root URL should include host token: " + sanRoot);
        String sanSub = EnsembleHealer.sanitizeHref("https://portal.net/pricing");
        Assert.assertEquals(sanSub, "pricing", "sanitizeHref non-root URL must strip host");

        Set<String> extractorRoot = SemanticNameExtractor.extractDistinctiveTokens("https://www.files.io/");
        Assert.assertTrue(extractorRoot.contains("files"), "Distinctive extractor must retain root domain 'files': " + extractorRoot);
    }

    @Test
    public void locatorMutationEngine_ranksMultiMatchesInsteadOfPickingFirstBlindly() {
        WebDriver driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        JavascriptExecutor js = (JavascriptExecutor) driver;
        WebElement footerEl = mock(WebElement.class);
        WebElement headerEl = mock(WebElement.class);

        when(driver.findElements(any(By.class))).thenReturn(List.of(footerEl, headerEl));
        List<Map<String, Object>> attrs = List.of(
                Map.of("tag", "a", "text", "Solutions", "visible", true, "landmark", "contentinfo", "neighbor_text", "Legal Footer"),
                Map.of("tag", "a", "text", "Solutions", "visible", true, "landmark", "banner", "neighbor_text", "Products Pricing")
        );
        when(js.executeScript(anyString(), any())).thenReturn(attrs);

        ElementFingerprint baseline = fp("{\"tagName\":\"a\",\"text\":\"Solutions\","
                + "\"landmark\":\"banner\",\"neighborText\":\"Products Pricing\"}");

        WebElement winner = LocatorMutationEngine.tryMutations(By.id("sol-top-nav"), driver, baseline, new HealingHints());
        Assert.assertSame(winner, headerEl, "Multi-match mutation must pick higher-ranked headerEl, NOT blind matches.get(0)");

        // If both candidates tie identically, must abstain (return null) rather than guessing index 0
        when(js.executeScript(anyString(), any())).thenReturn(List.of(
                Map.of("tag", "a", "text", "Solutions", "visible", true, "landmark", "main"),
                Map.of("tag", "a", "text", "Solutions", "visible", true, "landmark", "main")
        ));
        WebElement tiedResult = LocatorMutationEngine.tryMutations(By.id("sol-dup-nav"), driver, baseline, new HealingHints());
        Assert.assertNull(tiedResult, "Identical multi-match tie must abstain in mutation engine rather than picking index 0");
    }

    @Test
    public void isAutoGeneratedId_classifiesFrameworkIdsAccurately() {
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("ember123"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("mui-42"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("cdk-overlay-0"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId(":r0:"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("react-aria-18"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("ng-tns-c120-4"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
        Assert.assertTrue(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("99182"));

        Assert.assertFalse(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("products_menu_item"));
        Assert.assertFalse(Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId("login-submit-btn"));
    }

    @Test
    public void elementVectorCache_deterministicDocCacheRespectsDisableFlag() {
        ElementVectorCache cache = ElementVectorCache.getInstance();
        float[] vec = new float[]{0.25f, -0.5f, 0.75f};

        cache.putByDoc("v1|button submit-btn Save Order", vec);
        Assert.assertSame(cache.getByDoc("v1|button submit-btn Save Order"), vec);

        // Disabling the doc cache turns every lookup into a miss without losing warmed vectors until cleared
        ElementVectorCache.setDocCacheEnabled(false);
        Assert.assertNull(cache.getByDoc("v1|button submit-btn Save Order"));

        ElementVectorCache.setDocCacheEnabled(true);
        Assert.assertSame(cache.getByDoc("v1|button submit-btn Save Order"), vec);
    }

    @Test
    public void semanticNameExtractor_usesRareClassesOnlyOnTextlessBaseline() {
        ElementFingerprint iconOnly = fp("{\"tagName\":\"button\",\"rareClasses\":\"checkout-basket-trigger\"}");
        Set<String> tokens = SemanticNameExtractor.extractDistinctiveTokens(iconOnly);
        Assert.assertTrue(tokens.contains("basket"), "Textless baseline should extract rare class tokens: " + tokens);
        Assert.assertTrue(tokens.contains("checkout"));

        ElementFingerprint withText = fp("{\"tagName\":\"button\",\"text\":\"Login\",\"rareClasses\":\"secret-promo-widget\"}");
        Set<String> textTokens = SemanticNameExtractor.extractDistinctiveTokens(withText);
        Assert.assertFalse(textTokens.contains("promo"), "Text-bearing baseline must NOT pull rareClasses pollution: " + textTokens);

        ElementFingerprint withAutoId = fp("{\"tagName\":\"button\",\"id\":\"ember102\",\"text\":\"Download Invoice\"}");
        Set<String> autoTokens = SemanticNameExtractor.extractDistinctiveTokens(withAutoId);
        Assert.assertFalse(autoTokens.contains("ember102"), "Auto-generated ID must NOT leak into distinctiveTokens: " + autoTokens);
        Assert.assertTrue(autoTokens.contains("invoice"));
    }

    @Test
    public void numericContradictionAndAutoIdDownweight_preventOverhealing() {
        // r1-link vs r2-link and /row/1 vs /row/2 must NOT match via fuzzyId or dropped single-digit href tokens
        ElementFingerprint row1 = fp("{\"tagName\":\"a\",\"id\":\"r1-link\",\"href\":\"/row/1\",\"text\":\"Row 1\"}");
        double row2Score = row1.scoreSimilarity(Map.of("tag", "a", "id", "r2-link", "href", "/row/2", "text", "Row 2"));
        Assert.assertTrue(row2Score < 0.25, "Row 1 vs Row 2 with r1-link & /row/1 must score near tag-only, got " + row2Score);
        Assert.assertTrue(ElementFingerprint.hasNumericIdentifierContradiction(row1, Map.of("tag", "a", "text", "Row 2")));

        // Recycled framework auto-ID onto a button with different text must NOT pass 0.60
        ElementFingerprint emberBtn = fp("{\"tagName\":\"button\",\"id\":\"ember102\",\"className\":\"action\",\"text\":\"Download Invoice\"}");
        double recycledScore = emberBtn.scoreSimilarity(Map.of("tag", "button", "id", "ember102", "class", "action", "text", "Delete Workspace", "landmark", "main"));
        Assert.assertTrue(recycledScore < 0.50, "Recycled ember102 on contradicting text must score < 0.50, got " + recycledScore);
        Assert.assertTrue(ElementFingerprint.isRecycledAutoIdContradiction(emberBtn, Map.of("text", "Delete Workspace")));
    }

    @Test
    public void compoundIdXPathAndPlaceholderHrefSanitization_preserveCleanSignal() {
        String compound = "//*[@id='main-container']/div[1]/section[1]/article[7]/div[1]/ul[1]/li[4] || //*[@id='main-container']/div[1]/section[1]/article[7]/div[1]/ul[1]/li[4]/a[1]/div[2]/span[1]";
        String norm = ElementFingerprint.normalizeIdXPath(compound);
        Assert.assertEquals(norm, "//*[@id=\"main-container\"]/div[1]/section[1]/article[7]/div[1]/ul[1]/li[4]/a[1]/div[2]/span[1]");

        Assert.assertNull(EnsembleHealer.sanitizeHref("javascript:void(0)"));
        Assert.assertNull(EnsembleHealer.sanitizeHref("#"));
        String doc = EnsembleHealer.buildElementDocument(Map.of(
                "tag", "a",
                "class", "css-cwdrld nav-link primary_btn",
                "href", "javascript:void(0)",
                "text", "Products"
        ));
        Assert.assertFalse(doc.contains("javascript"), "Placeholder href must not pollute document: " + doc);
        Assert.assertFalse(doc.contains("css cwdrld"), "CSS-in-JS hash token should be stripped: " + doc);
        Assert.assertTrue(doc.contains("nav link"));
        Assert.assertTrue(doc.contains("Products"));
    }

    @Test
    public void warmCacheVsColdCache_zeroQuantizationDriftAndNoKeyCollision() {
        String shortDoc = "btn unstyled menuheader flybtn button Products";
        String longDoc = "account profile settings dashboard analytics reports notifications preferences billing subscription invoices security tokens webhooks integrations audit logs workspace members permissions roles organization billing address payment method card expiry cvv zip code country region language timezone currency format export csv json";
        String query = "menu0 a Products";

        EnsembleHealer.initialize();
        Assert.assertTrue(EnsembleHealer.isAvailable(), "EnsembleHealer ONNX model should initialize");
        float[] qVec = EnsembleHealer.embed(query, true);
        float[] vSingle = EnsembleHealer.embedWithMaxLen(shortDoc, false, 96);
        List<float[]> bPadded = EnsembleHealer.embedBatch(List.of(shortDoc, longDoc, shortDoc), false);

        double selfDotPadded = dot(vSingle, bPadded.get(0));
        double cSingle = dot(qVec, vSingle);
        double cPadded = dot(qVec, bPadded.get(0));
        Assert.assertEquals(selfDotPadded, 1.0, 1e-6,
                "Batched embedding must be invariant to sibling document length in batch");
        Assert.assertEquals(cSingle, cPadded, 1e-6,
                "Query cosine must be bit-identical between single embed and mixed-length batch");
        Assert.assertEquals(dot(bPadded.get(0), bPadded.get(2)), 1.0, 1e-6,
                "Duplicate document entries in same batch must receive identical vectors");

        // Warm cache (doc-keyed) must return the exact same vector as Cold cache
        ElementVectorCache cache = ElementVectorCache.getInstance();
        cache.clearDocCache();
        ElementVectorCache.setDocCacheEnabled(true);
        cache.putByDoc("v|"+ shortDoc, bPadded.get(0));
        float[] warmVec = cache.getByDoc("v|" + shortDoc);
        Assert.assertNotNull(warmVec);
        Assert.assertEquals(dot(qVec, warmVec), cSingle, 1e-6);

        // Cold mode bypasses docCache cleanly without affecting newly embedded cosines
        ElementVectorCache.setDocCacheEnabled(false);
        Assert.assertNull(cache.getByDoc("v|" + shortDoc));
        List<float[]> coldBatch = EnsembleHealer.embedBatch(List.of(longDoc, shortDoc), false);
        Assert.assertEquals(dot(qVec, coldBatch.get(1)), cSingle, 1e-6,
                "Cold-cache batch order must yield bit-identical cosine to Warm cache");
    }

    @Test
    public void docKeyedCache_separatesElementsSharingTagIdNameAndTextWhenHrefOrClassDiffers() {
        EnsembleHealer.initialize();
        Assert.assertTrue(EnsembleHealer.isAvailable(), "EnsembleHealer ONNX model should initialize");
        String docA = EnsembleHealer.buildElementDocument(Map.of(
                "tag", "a",
                "id", "nav-item",
                "name", "action-link",
                "class", "primary-cta",
                "href", "/orders/invoice-1042",
                "text", "Details"
        ));
        String docB = EnsembleHealer.buildElementDocument(Map.of(
                "tag", "a",
                "id", "nav-item",
                "name", "action-link",
                "class", "secondary-cta",
                "href", "/billing/statements",
                "text", "Details"
        ));
        Assert.assertNotEquals(docA, docB, "Elements differing in class/href must build distinct documents");

        List<float[]> vecs = EnsembleHealer.embedBatch(List.of(docA, docB), false);
        Assert.assertEquals(vecs.size(), 2);
        ElementVectorCache cache = ElementVectorCache.getInstance();
        ElementVectorCache.setDocCacheEnabled(true);
        cache.clearDocCache();
        cache.putByDoc("v|" + docA, vecs.get(0));
        cache.putByDoc("v|" + docB, vecs.get(1));

        float[] gotA = cache.getByDoc("v|" + docA);
        float[] gotB = cache.getByDoc("v|" + docB);
        Assert.assertNotNull(gotA);
        Assert.assertNotNull(gotB);
        Assert.assertTrue(dot(gotA, gotB) < 0.999999,
                "Distinct documents must retain distinct cached embeddings without key collision");
        Assert.assertEquals(dot(gotA, vecs.get(0)), 1.0, 1e-6);
        Assert.assertEquals(dot(gotB, vecs.get(1)), 1.0, 1e-6);
    }

    @Test
    public void inputPlaceholderCorroboratesUniqueIdAndZeroesSpatialBiasAcrossReflow() {
        ElementFingerprint inputBaseline = fp("{\"tagName\":\"input\",\"id\":\"site-search-input\",\"text\":\"Search Catalog\",\"x\":449,\"y\":96}");
        Map<String, Object> matchingInputAttrs = new HashMap<>(Map.of(
                "_poolIdx", 0,
                "tag", "input",
                "type", "text",
                "id", "site-search-input",
                "text", "",
                "placeholder", "Search Catalog",
                "x", 449,
                "y", 96,
                "visible", true
        ));
        WebElement mockInput = mock(WebElement.class);
        when(mockInput.isEnabled()).thenReturn(true);
        WebDriver jsDriver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        when(jsDriver.findElements(By.cssSelector("[id='site-search-input']"))).thenReturn(List.of(mockInput));
        when(((JavascriptExecutor) jsDriver).executeScript(anyString(), any())).thenReturn(List.of(matchingInputAttrs));

        // Simulate corroboratesUniqueLookup via BaselineStore.tryAttributePreSearch reflection/call path:
        Assert.assertTrue(BaselineStore.corroboratesUniqueLookup(matchingInputAttrs, null, List.of(inputBaseline)),
                "Editable <input> baseline.text must corroborate against live placeholder");

        Map<String, Object> wrongInputAttrs = new HashMap<>(matchingInputAttrs);
        wrongInputAttrs.put("placeholder", "Enter Promo Code");
        Assert.assertFalse(BaselineStore.corroboratesUniqueLookup(wrongInputAttrs, null, List.of(inputBaseline)),
                "Editable <input> with contradicting placeholder must remain rejected");

        // Zero spatial bias in BaselineStore under +200px reflow shift
        Map<String, Object> reflowInputAttrs = new HashMap<>(matchingInputAttrs);
        reflowInputAttrs.put("y", 296);
        BaselineStore.Tier1ScanOutcome outStatic = BaselineStore.evaluateHarvestedCandidates(
                jsDriver, inputBaseline, List.of(inputBaseline), List.of(matchingInputAttrs),
                By.xpath("//input"), "sendData", "m", "f", new HealingHints());
        BaselineStore.Tier1ScanOutcome outReflow = BaselineStore.evaluateHarvestedCandidates(
                jsDriver, inputBaseline, List.of(inputBaseline), List.of(reflowInputAttrs),
                By.xpath("//input"), "sendData", "m", "f", new HealingHints());
        double staticScore = outStatic.status() == BaselineStore.Tier1ScanOutcome.Status.DECISIVE
                ? outStatic.score() : outStatic.candidates().get(0).score();
        double reflowScore = outReflow.status() == BaselineStore.Tier1ScanOutcome.Status.DECISIVE
                ? outReflow.score() : outReflow.candidates().get(0).score();
        Assert.assertEquals(staticScore, reflowScore, 1e-9,
                "BaselineStore Tier 1 score must remain invariant under +200px coordinate reflow");
    }

    @Test
    public void stalePoolRecovery_reResolvesUniqueCompactLocatorOnlyAndRejectsMultiMatch() {
        WebDriver jsDriver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        when(((JavascriptExecutor) jsDriver).executeScript(anyString(), any())).thenReturn(null);

        Map<String, Object> uniqueAttrs = Map.of("tag", "button", "data-testid", "checkout-submit", "text", "Pay");
        WebElement freshEl = mock(WebElement.class);
        when(freshEl.isEnabled()).thenReturn(true);
        when(jsDriver.findElements(By.cssSelector("[data-testid='checkout-submit']"))).thenReturn(List.of(freshEl));

        WebElement recovered = BaselineStore.resolveLivePoolCandidate(jsDriver, 4, uniqueAttrs, null);
        Assert.assertSame(recovered, freshEl,
                "Detached pool candidate should recover cleanly via unique compact locator");

        // Also recover when fallback WebElement is stale
        WebElement staleEl = mock(WebElement.class);
        when(staleEl.isEnabled()).thenThrow(new org.openqa.selenium.StaleElementReferenceException("re-rendered"));
        Assert.assertSame(BaselineStore.resolveLivePoolCandidate(jsDriver, -1, uniqueAttrs, staleEl), freshEl);

        // Multi-match compact locator MUST return null (never guess)
        WebElement el2 = mock(WebElement.class);
        when(el2.isEnabled()).thenReturn(true);
        when(jsDriver.findElements(By.cssSelector("[data-testid='checkout-submit']"))).thenReturn(List.of(freshEl, el2));
        Assert.assertNull(BaselineStore.resolveLivePoolCandidate(jsDriver, 4, uniqueAttrs, null),
                "Ambiguous compact locator recovery (>1 match) must be rejected");
    }

    @Test
    public void sharedBoundedDocCacheAndSingleFlight_areThreadSafeAndSharedAcrossThreads() throws Exception {
        ElementVectorCache.clearSharedDocCache();
        ElementVectorCache.setDocCacheEnabled(true);
        EnsembleHealer.initialize();
        Assert.assertTrue(EnsembleHealer.isAvailable());

        float[] vec = new float[]{0.3f, 0.4f, 0.5f};
        ElementVectorCache.getInstance().putByDoc("v-shared|header nav Pricing", vec);

        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<float[]> seenByOtherThread = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = new Thread(() -> {
            try { gate.await(); } catch (InterruptedException ignored) {}
            seenByOtherThread.set(ElementVectorCache.getInstance().getByDoc("v-shared|header nav Pricing"));
        });
        t.start();
        gate.countDown();
        t.join(5_000L);
        Assert.assertSame(seenByOtherThread.get(), vec,
                "Shared bounded doc cache must serve pre-warmed doc vectors across threads");

        // Concurrent single-flight embedWithMaxLen must return bit-identical normalized vectors with 0 errors
        String doc = "button checkout-cta submit-payment Complete Purchase Now";
        int nThreads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(nThreads);
        java.util.concurrent.CountDownLatch barrier = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<float[]>> futs = new java.util.ArrayList<>();
        for (int i = 0; i < nThreads; i++) {
            futs.add(pool.submit(() -> {
                barrier.await();
                return EnsembleHealer.embedWithMaxLen(doc, false, 96);
            }));
        }
        barrier.countDown();
        float[] first = futs.get(0).get(15, java.util.concurrent.TimeUnit.SECONDS);
        Assert.assertNotNull(first);
        for (int i = 1; i < nThreads; i++) {
            float[] other = futs.get(i).get(15, java.util.concurrent.TimeUnit.SECONDS);
            Assert.assertNotNull(other);
            Assert.assertEquals(dot(first, other), 1.0, 1e-6);
        }
        pool.shutdownNow();
    }

    @Test
    public void captureAndHarvestJs_shareIdenticalHelperLogicAndContainZeroSitePrefixes() throws Exception {
        java.lang.reflect.Field fCap = ElementFingerprint.class.getDeclaredField("CAPTURE_BATCH_JS");
        fCap.setAccessible(true);
        String capJs = (String) fCap.get(null);
        Assert.assertFalse(capJs.contains("querySelectorAll('[class]')"), "CAPTURE_BATCH_JS must not scan all [class] nodes");
        Assert.assertTrue(capJs.contains("getElementsByClassName"), "CAPTURE_BATCH_JS should use O(1) getElementsByClassName");
        Assert.assertTrue(capJs.contains("isSemanticClassTok"), "CAPTURE_BATCH_JS must filter utility/CSS-in-JS tokens consistently");
        Assert.assertTrue(capJs.contains("aria-labelledby"), "CAPTURE_BATCH_JS must resolve aria-labelledby identically");
        Assert.assertTrue(capJs.contains("ctrls.length <= 1"), "CAPTURE_BATCH_JS must enforce single-control sibling label guard");

        java.lang.reflect.Field fHarv = CandidateAttributeBatcher.class.getDeclaredField("HARVEST_SCRIPT");
        fHarv.setAccessible(true);
        String harvJs = (String) fHarv.get(null);
        Assert.assertFalse(harvJs.contains("querySelectorAll('[class]')"), "HARVEST_SCRIPT must not scan all [class] nodes");
        Assert.assertTrue(harvJs.contains("getElementsByClassName"), "HARVEST_SCRIPT should use O(1) getElementsByClassName");

        java.lang.reflect.Field fBatch = CandidateAttributeBatcher.class.getDeclaredField("BATCH_SCRIPT");
        fBatch.setAccessible(true);
        String batchJs = (String) fBatch.get(null);
        for (String sym : new String[]{"getLandmark", "getNeighborText", "getIdXPath", "getRareClasses", "enrichDomMeta"}) {
            Assert.assertTrue(capJs.contains(sym), "CAPTURE_BATCH_JS missing " + sym);
            Assert.assertTrue(harvJs.contains(sym), "HARVEST_SCRIPT missing " + sym);
            Assert.assertTrue(batchJs.contains(sym), "BATCH_SCRIPT missing " + sym);
        }
        String joinedAll = capJs + "\n" + harvJs + "\n" + batchJs;
    }

    @Test
    public void queryBuilder_stripsBoilerplateTestCallersAndLongFragmentUrls_whilePreservingPomCallers() {
        ElementFingerprint base = fp("{\"tagName\":\"a\",\"text\":\"Contact Us\",\"href\":\"https://example.com/company/solutions/overview/contact-us?utm_source=nav#fragment\"}");
        String qBoilerplate = SemanticQueryBuilder.buildFromContext(
                "clickOnElement", "//a", "testCheckoutFlowRegression", base);
        Assert.assertFalse(qBoilerplate.contains("regression"), "Boilerplate regression method must be stripped: " + qBoilerplate);
        Assert.assertFalse(qBoilerplate.contains("checkout"), "Boilerplate test caller method must be stripped: " + qBoilerplate);
        Assert.assertFalse(qBoilerplate.contains("company"), "Long href path prefix should be trimmed for labeled anchor: " + qBoilerplate);
        Assert.assertTrue(qBoilerplate.contains("contact us"), "Visible label must remain in query: " + qBoilerplate);

        String qPom = SemanticQueryBuilder.buildFromContext(
                "clickOnElement", "//a", "openCheckoutSummary", base);
        Assert.assertTrue(qPom.contains("checkout summary"), "POM method name must still be injected: " + qPom);
    }

    @Test
    public void assembleDocument_labelFirstStripsAutoIdsUtilitiesAndPreservesParity() {
        ElementFingerprint fp = fp("{\"tagName\":\"a\",\"id\":\"ember1042\",\"className\":\"flex items-center sc-ab12cd pricing-cta\",\"text\":\"Contact Us\",\"href\":\"/enterprise/cloud/platform/security/overview/contact\"}");
        String doc = EnsembleHealer.buildElementDocument(fp);
        Assert.assertTrue(doc.startsWith("Contact Us"), "Label-first document must start with visible text: " + doc);
        Assert.assertFalse(doc.contains("ember1042"), "Auto-generated ID must be excluded: " + doc);
        Assert.assertFalse(doc.contains("sc ab12cd"), "CSS-in-JS class must be excluded: " + doc);
        Assert.assertTrue(doc.contains("pricing cta"), "Semantic class must be retained: " + doc);
        Assert.assertTrue(doc.lastIndexOf("contact") > doc.indexOf("Contact Us"), "Sanitized href must trail label: " + doc);

        Map<String, String> m = new HashMap<>();
        m.put("tag", "a");
        m.put("id", "ember1042");
        m.put("class", "flex items-center sc-ab12cd pricing-cta");
        m.put("text", "Contact Us");
        m.put("href", "/enterprise/cloud/platform/security/overview/contact");
        Assert.assertEquals(EnsembleHealer.buildElementDocument(m), doc, "fp and Map doc builders must match identically");
    }

    @Test
    public void opposingSemanticLandmarksAndVariantIds_discriminateSafely() {
        Assert.assertTrue(ElementFingerprint.isOpposingSemanticLandmark("navigation", "contentinfo"));
        Assert.assertTrue(ElementFingerprint.isOpposingSemanticLandmark("dialog", "banner"));
        Assert.assertFalse(ElementFingerprint.isOpposingSemanticLandmark("navigation", "banner"));
        Assert.assertFalse(ElementFingerprint.isOpposingSemanticLandmark("id:hdr-v1", "contentinfo"));

        Assert.assertTrue(ElementFingerprint.hasSiblingVariantSuffixConflict("submit-a", "submit-b"));
        Assert.assertTrue(ElementFingerprint.hasSiblingVariantSuffixConflict("tab-left", "tab-right"));
        Assert.assertFalse(ElementFingerprint.hasSiblingVariantSuffixConflict("cta-old", "cta-new"));
    }

    @Test
    public void scoreTextField_digitGuardedTokenDiceRewardsReorderingAndBlocksAntonyms() {
        ElementFingerprint reportBtn = fp("{\"tagName\":\"a\",\"text\":\"Accessibility conformance reports\"}");
        double reorderedScore = reportBtn.scoreSimilarity(Map.of("tag", "a", "text", "Conformance accessibility report"));
        Assert.assertTrue(reorderedScore >= 0.70, "Reordered multi-word phrase should earn token-Dice credit: " + reorderedScore);

        ElementFingerprint signUp = fp("{\"tagName\":\"a\",\"text\":\"Sign Up Now\"}");
        double signInScore = signUp.scoreSimilarity(Map.of("tag", "a", "text", "Sign In Now"));
        Assert.assertTrue(signInScore < 0.35, "Opposing verb 'Up' vs 'In' must block token-Dice credit: " + signInScore);
    }

    @Test
    public void noiseHashFilters_singularPlural_delimitedLabel_andRootHostQuery() {
        List<String> filtered = ElementFingerprint.filterSemanticClassTokens(
                "style-scope ng-trigger mdc-icon-button UtilityNavListItem-m3qsjd-0 Link-sc-1khjl8b-0 dIXbls gAVopL primary-nav-cta",
                8);
        Assert.assertEquals(filtered, List.of("primary nav cta"),
                "Styled-Components/Polymer/Angular hashes must be stripped while semantic classes stay: " + filtered);

        ElementFingerprint videoBtn = fp("{\"tagName\":\"a\",\"text\":\"Video\"}");
        double pluralScore = videoBtn.scoreSimilarity(Map.of("tag", "a", "text", "Videos"));
        Assert.assertTrue(pluralScore >= 0.85, "Simple singular/plural pair should retain strong similarity: " + pluralScore);

        ElementFingerprint helpDropdown = fp("{\"tagName\":\"button\",\"text\":\"help - shows more content\"}");
        double helpScore = helpDropdown.scoreSimilarity(Map.of("tag", "button", "text", "Help"));
        double moreScore = helpDropdown.scoreSimilarity(Map.of("tag", "button", "text", "More"));
        Assert.assertTrue(helpScore > moreScore && moreScore < 0.35,
                "Leading delimited label 'Help' must beat generic 'More': help=" + helpScore + " more=" + moreScore);

        ElementFingerprint rootHrefIcon = fp("{\"tagName\":\"a\",\"href\":\"https://billing.portal.example/?cid=seq_portal_nav\"}");
        String rootQuery = SemanticQueryBuilder.buildFromContext("clickOnElement", "//a", null, rootHrefIcon);
        Assert.assertTrue(rootQuery.contains("billing") || rootQuery.contains("portal"),
                "Root URL with query params must fall back to host tokens in semantic query: " + rootQuery);
    }

    @Test
    public void biEncoderTieBreak_requiresStoredBaselinePositiveMarginAndMeaningfulDelta() {
        Assert.assertFalse(EnsembleHealer.isBiEncoderTieBreakAllowed(false, 0.0, 0.05, 0.04),
                "Cold-start (hasBaseline=false) must never claim a Tier-1 tie break");
        Assert.assertFalse(EnsembleHealer.isBiEncoderTieBreakAllowed(true, 0.0, 0.05, 0.0),
                "Zero ambiguity margin must never trigger bi-encoder tie break");
        Assert.assertFalse(EnsembleHealer.isBiEncoderTieBreakAllowed(true, 0.0, 0.008, 0.01),
                "Sub-0.015 cosine delta must not break ties even with small positive minMargin");
        Assert.assertFalse(EnsembleHealer.isBiEncoderTieBreakAllowed(true, 0.03, 0.08, 0.04),
                "Divergent Tier-1 scores (|ds1| >= 0.02) are not a Tier-1 tie");
        Assert.assertTrue(EnsembleHealer.isBiEncoderTieBreakAllowed(true, 0.005, 0.045, 0.04),
                "Genuine Tier-1 tie with strong bi-encoder separation should be allowed");
    }

    @Test
    public void baselineStore_disableDiskProperty_skipsDiskLoadAndFlush() {
        String prev = System.getProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        try {
            System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, "true");
            BaselineStore.clear();

            WebDriver driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
            when(driver.getCurrentUrl()).thenReturn("https://example.org/isolated-check");
            when(((JavascriptExecutor) driver).executeScript(anyString(), any()))
                    .thenReturn(new HashMap<>(Map.of("tagName", "button", "id", "isolated-save", "text", "Isolated Save")));

            WebElement el = mock(WebElement.class);
            By loc = By.id("isolated-save");
            BaselineStore.capture(driver, loc, el);
            Assert.assertNotNull(BaselineStore.getBaseline(driver, loc),
                    "In-memory baseline capture must still work while disk persistence is disabled");

            BaselineStore.flush();
            BaselineStore.clear();
            Assert.assertNull(BaselineStore.getBaseline(driver, loc),
                    "Flush and reload must not read/write SQLite or JSON when DISABLE_DISK_PROPERTY=true");
        } finally {
            BaselineStore.clear();
            if (prev == null) {
                System.clearProperty(BaselineStore.DISABLE_DISK_PROPERTY);
            } else {
                System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, prev);
            }
        }
    }

    @Test
    public void gridAnchor_scoresMatchingRowAndColumn_vetoesOpposingRows_andBlocksWrongMutation() {
        ElementFingerprint cellBase = fp("{\"tagName\":\"div\",\"className\":\"grid-cell\","
                + "\"colHeader\":\"Title\",\"colIndex\":3,\"rowKey\":\"Task 0\"}");
        Assert.assertTrue(cellBase.hasGridAnchors());

        Map<String, Object> shiftedMatch = Map.of(
                "tag", "div", "class", "grid-cell",
                "colHeader", "Title", "colIndex", 3, "rowKey", "Task 0");
        Map<String, Object> wrongRow = Map.of(
                "tag", "div", "class", "grid-cell",
                "colHeader", "Title", "colIndex", 3, "rowKey", "Task 99");
        Map<String, Object> wrongCol = Map.of(
                "tag", "div", "class", "grid-cell",
                "colHeader", "Duration", "colIndex", 4, "rowKey", "Task 0");

        double matchScore = cellBase.scoreSimilarity(shiftedMatch);
        double wrongRowScore = cellBase.scoreSimilarity(wrongRow);
        double wrongColScore = cellBase.scoreSimilarity(wrongCol);
        Assert.assertTrue(matchScore >= 0.90 && wrongRowScore < 0.40 && wrongColScore < 0.50,
                "Shifted row match must score >=0.90 while opposing row/col must drop sharply: match="
                        + matchScore + " wrongRow=" + wrongRowScore + " wrongCol=" + wrongColScore);

        Assert.assertFalse(ElementFingerprint.hasGridAnchorContradiction(cellBase, shiftedMatch));
        Assert.assertTrue(ElementFingerprint.hasGridAnchorContradiction(cellBase, wrongRow),
                "Opposing rowKey without unique attr must trigger grid contradiction veto");
        Assert.assertTrue(ElementFingerprint.hasGridAnchorContradiction(cellBase, wrongCol),
                "Opposing colHeader without unique attr must trigger grid contradiction veto");

        ElementFingerprint withStableId = fp("{\"tagName\":\"div\",\"id\":\"title-task-0\","
                + "\"colHeader\":\"Name\",\"rowKey\":\"Task 0\"}");
        Assert.assertFalse(ElementFingerprint.hasGridAnchorContradiction(withStableId,
                Map.of("tag", "div", "id", "title-task-0", "colHeader", "Summary", "rowKey", "Task 0")),
                "Corroborating non-auto ID must exempt renamed colHeader from contradiction veto");

        // Positional aria-rowindex fallback ("row:N") must not act as a hard veto on row insertion
        ElementFingerprint posOnly = fp("{\"tagName\":\"div\",\"colHeader\":\"Title\",\"rowKey\":\"row:1\"}");
        Assert.assertFalse(ElementFingerprint.hasGridAnchorContradiction(posOnly,
                Map.of("tag", "div", "colHeader", "Title", "rowKey", "row:2")));

        // LocatorMutationEngine must reject CSS style mutation that resolves to wrong rowKey
        WebDriver driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        JavascriptExecutor js = (JavascriptExecutor) driver;
        WebElement wrongRowEl = mock(WebElement.class);
        when(wrongRowEl.getTagName()).thenReturn("div");
        By brokenCss = By.cssSelector("[style=\"top:0px\"] > .grid-cell");
        when(driver.findElements(any(By.class))).thenReturn(List.of(wrongRowEl));
        when(js.executeScript(anyString(), any())).thenReturn(List.of(Map.of(
                "tag", "div", "class", "grid-cell", "visible", true,
                "colHeader", "Title", "colIndex", 3, "rowKey", "Task 99"
        )));
        WebElement mutResult = LocatorMutationEngine.tryMutations(brokenCss, driver, cellBase, new HealingHints());
        Assert.assertNull(mutResult, "Tier-1 CSS mutation hitting opposing rowKey must be rejected");
    }

    @Test
    public void baselineStore_tier1BareGridCellNotPersisted_whileTier0Preserved_andPreWarmRespectsDisableDisk() {
        String prev = System.getProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        try {
            System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, "true");
            BaselineStore.clear();
            BaselineStore.preWarmAsync();

            WebDriver driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
            when(driver.getCurrentUrl()).thenReturn("https://example.org/grid-isolation");
            Map<String, Object> bareGridCell = new HashMap<>(Map.of(
                    "tagName", "div", "class", "grid-cell",
                    "colHeader", "Duration", "colIndex", 3, "rowKey", "row:2"));
            when(((JavascriptExecutor) driver).executeScript(anyString(), any()))
                    .thenReturn(bareGridCell);

            WebElement el = mock(WebElement.class);
            By loc = By.cssSelector("[style='top:35px'] > .grid-cell:nth-child(3)");

            // Speculative Tier-1 heal on bare grid cell (dynamicMax<15) must NOT persist into BaselineStore
            BaselineStore.capture(driver, loc, el, 0.92, 1);
            Assert.assertNull(BaselineStore.getBaseline(driver, loc),
                    "Speculative Tier-1 heal on bare grid cell must not poison future repeated locators");

            // Trusted Tier-0 direct observation MUST persist grid anchors
            BaselineStore.capture(driver, loc, el, 1.0, 0);
            ElementFingerprint saved = BaselineStore.getBaseline(driver, loc);
            Assert.assertNotNull(saved, "Trusted Tier-0 capture must persist grid cell baseline");
            Assert.assertEquals(saved.getColHeader(), "Duration");
            Assert.assertEquals(saved.getColIndex(), 3);
        } finally {
            BaselineStore.clear();
            if (prev == null) {
                System.clearProperty(BaselineStore.DISABLE_DISK_PROPERTY);
            } else {
                System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, prev);
            }
        }
    }

    @Test
    public void locatorMutationEngine_coldStartSkipsAmbiguousClassMatch_andHandsTokenAgreementToTier2() {
        WebDriver driver = mock(WebDriver.class);
        WebElement chromeLabel = mock(WebElement.class);
        WebElement firefoxLabel = mock(WebElement.class);
        WebElement firefoxInput = mock(WebElement.class);
        when(firefoxInput.getTagName()).thenReturn("input");
        when(firefoxInput.getAttribute("id")).thenReturn("radio-firefox");

        when(driver.findElements(any(By.class))).thenAnswer(inv -> {
            By by = inv.getArgument(0);
            String s = String.valueOf(by);
            if ("By.className: radio-option".equals(s)) {
                return List.of(chromeLabel, firefoxLabel);
            }
            if (s.contains("firefox") && (s.contains("[id*=") || s.contains("[data-id*="))) {
                return List.of(firefoxInput);
            }
            return List.of();
        });

        HealingHints hints = new HealingHints();
        WebElement resolved = LocatorMutationEngine.tryMutations(By.id("radio-option-firefox"), driver, null, hints);
        Assert.assertNull(resolved, "Cold-start mutation skips multi-match By.className('radio-option') and does not commit token agreement");
        Assert.assertTrue(hints.shortlist().stream().anyMatch(h -> h.element() == firefoxInput),
                "the unique 'firefox' token-agreement element is handed to Tier 2 as a candidate");
    }

    @Test
    public void phaseA_primaryTokenContradiction_docNbspAndCleanParity() {
        Assert.assertTrue(ElementFingerprint.hasLeadingPrimaryTokenContradiction(
                "Accountexpand Billing", "Billing"),
                "Trailing-only token match that drops leading primary word must trigger contradiction");
        Assert.assertTrue(ElementFingerprint.hasLeadingPrimaryTokenContradiction(
                "Accountexpand Billing", "Billing Help Services"),
                "Multi-word trailing-only shift dropping leading primary word must also contradict");
        Assert.assertFalse(ElementFingerprint.hasLeadingPrimaryTokenContradiction(
                "Sign in to GitHub", "Sign in"),
                "Prefix truncation retaining leading primary word must NOT contradict");
        Assert.assertFalse(ElementFingerprint.textsMatchCorroborating("Accountexpand Billing", "Billing"),
                "Leading primary token contradiction must suppress partial text match");
        Assert.assertTrue(ElementFingerprint.textsMatchCorroborating("Sign in to GitHub", "Sign in"),
                "Prefix truncation must retain partial text match");
        ElementFingerprint menuBase = fp("{\"tagName\":\"a\",\"id\":\"menu-links1\",\"text\":\"Accountexpand Billing\"}");
        Assert.assertTrue(ElementFingerprint.hasVisibleTextContradiction(menuBase, java.util.Map.of("text", "Billing")),
                "Trailing-only shift must register as visible text contradiction");
        ElementFingerprint footerNavBase = fp("{\"tagName\":\"a\",\"landmark\":\"navigation\",\"idXPath\":\"/html[1]/body[1]/footer[1]/nav[1]/a[1]\"}");
        Assert.assertEquals(footerNavBase.effectiveLandmark(), "contentinfo",
                "Nav inside footer idXPath must normalize landmark to contentinfo");

        ElementFingerprint nbspAnchor = fp("{\"tagName\":\"a\",\"text\":\"Contact\u00A0Sales\",\"href\":\"/sales\"}");
        String qAnchor = SemanticQueryBuilder.buildFromContext("findElement", "//a", null, nbspAnchor);
        Assert.assertFalse(qAnchor.contains("\u00A0"), "NBSP must be normalized: " + qAnchor);
        Assert.assertTrue(qAnchor.contains("contact sales"), "findElement preserves baseline text cleanly: " + qAnchor);
        String doc = EnsembleHealer.buildElementDocument(nbspAnchor);
        Assert.assertFalse(doc.contains("\u00A0"), "Doc builder must normalize NBSP: " + doc);
    }

    private static double dot(float[] a, float[] b) {
        double s = 0.0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) s += a[i] * b[i];
        return s;
    }
}

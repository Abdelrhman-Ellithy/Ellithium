package Ellithium.core.ai.healing;

import Ellithium.core.ai.context.HealingContext;
import Ellithium.core.ai.models.HealingRequest;
import org.openqa.selenium.By;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Structured locator intent, call-site context, and the cold-start candidate filter (no browser). */
public class ColdIntentTest {

    private static ColdIntent parse(By by, String action) { return ColdIntent.parse(by, action, Map.of()); }

    private static Map<String, Object> el(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    // ───────────── parsing ─────────────

    @Test
    public void cssCompoundsSplitIntoTargetAndContainer() {
        ColdIntent i = parse(By.cssSelector("form#login-form > div.row input[data-testid='user-email']"), "sendData");
        Assert.assertEquals(i.kind, ColdIntent.Kind.CSS);
        Assert.assertEquals(i.tag, "input");
        Assert.assertEquals(i.attrWords.get("data-testid"), List.of("user", "email"));
        Assert.assertTrue(i.ancestorWords.containsAll(List.of("login", "form", "row")), i.ancestorWords.toString());
        Assert.assertFalse(i.positional);
        Assert.assertTrue(i.informative());
    }

    @Test
    public void xpathStepsYieldTagTextAndContainerWords() {
        ColdIntent i = parse(By.xpath("//div[@class='checkout-modal']//button[normalize-space()='Place order']"), "clickOnElement");
        Assert.assertEquals(i.tag, "button");
        Assert.assertEquals(i.textWords, List.of("place", "order"));
        Assert.assertTrue(i.ancestorWords.containsAll(List.of("checkout", "modal")), i.ancestorWords.toString());
        Assert.assertFalse(i.positional);

        ColdIntent attr = parse(By.xpath("//input[@name='firstName' and contains(@placeholder,'First name')]"), "sendData");
        Assert.assertEquals(attr.attrWords.get("name"), List.of("first"), attr.toString());
        Assert.assertEquals(attr.attrWords.get("placeholder"), List.of("first"));
    }

    @Test
    public void idNameAndLinkTextSplitCamelKebabAndSnakeCase() {
        Assert.assertEquals(parse(By.id("submitOrderBtn"), "clickOnElement").targetWords(), List.of("submit", "order"));
        Assert.assertEquals(parse(By.name("billing_address-line2"), "sendData").targetWords(), List.of("billing", "address", "line"));
        ColdIntent link = parse(By.linkText("Forgot your password?"), "clickOnElement");
        Assert.assertEquals(link.tag, "a");
        Assert.assertEquals(link.textWords, List.of("forgot", "your", "password"));
    }

    @Test
    public void positionalAndOpaqueLocatorsAreNotInformative() {
        ColdIntent grid = parse(By.cssSelector("#grid > div:nth-child(3) > div.slick-cell.l2"), "clickOnElement");
        Assert.assertTrue(grid.positional);
        Assert.assertFalse(grid.informative(), grid.toString());

        Assert.assertFalse(parse(By.xpath("(//button)[3]"), "clickOnElement").informative());
        Assert.assertFalse(parse(By.xpath("/html/body/div[2]/div[1]/span[4]"), "clickOnElement").informative());
        Assert.assertFalse(parse(By.cssSelector(".css-1a2b3c4"), "clickOnElement").informative(), "hash-like class");
        Assert.assertFalse(parse(By.tagName("button"), "clickOnElement").informative());

        Assert.assertFalse(parse(By.id("loginBtn"), "clickOnElement").informative(), "one meaningful word (btn is a widget word) is below the floor");
        Assert.assertTrue(parse(By.id("login-email-input"), "sendData").informative(), "two meaningful words");
        Assert.assertFalse(parse(By.xpath("//button[text()='Save']"), "clickOnElement").informative(), "one visible word alone");
        Assert.assertTrue(parse(By.xpath("//button[text()='Save order']"), "clickOnElement").informative());
    }

    @Test
    public void callSiteContextRescuesASparseLocator() {
        Map<String, Object> meta = Map.of(ColdIntent.FIELD, "saveSettingsButton", ColdIntent.CALLER, "clickSaveSettings");
        ColdIntent i = ColdIntent.parse(By.xpath("(//button)[3]"), "clickOnElement", meta);
        Assert.assertFalse(i.locatorInformativeness() >= 0.5);
        Assert.assertTrue(i.informative(), "field and method name say what the target is");
        Assert.assertTrue(i.queryText().contains("save") && i.queryText().contains("settings"), i.queryText());

        ColdIntent option = ColdIntent.parse(By.cssSelector("select:nth-of-type(2)"), "selectDropdownByText",
                Map.of(ColdIntent.OPTION_TEXT, "Canada"));
        Assert.assertTrue(option.informative(), "the option text identifies the dropdown");
    }

    @Test
    public void queryTextCarriesNoSelectorSyntaxOrNoise() {
        String q = parse(By.cssSelector("div.container > form#signup-form button[data-testid='btn-submit-registration']"), "clickOnElement").queryText();
        for (String noise : new String[]{"[", "]", "#", ".", ">", "=", "'", "btn", "div", "container", "data", "testid"}) {
            Assert.assertFalse(List.of(q.split(" ")).contains(noise) || (noise.length() == 1 && q.contains(noise)), "noise '" + noise + "' in: " + q);
        }
        Assert.assertTrue(q.startsWith("registration"), "widget words (submit, button) leave the embedded query: " + q);
        Assert.assertFalse(List.of(q.split(" ")).contains("submit"), q);
        Assert.assertTrue(q.contains("signup"), q);

        String step = ColdIntent.parse(By.id("x9"), "clickOnElement",
                Map.of(ColdIntent.BDD_STEP, "When the user clicks the Checkout button")).queryText();
        Assert.assertEquals(step, "checkout");
    }

    // ───────────── candidate compatibility ─────────────

    @Test
    public void typingNeedsAnEditableField() {
        ColdIntent i = parse(By.id("email"), "sendData");
        Assert.assertEquals(i.adjustment(el("tag", "div", "role", "gridcell")), ColdIntent.INCOMPATIBLE, "non-editable grid cell");
        Assert.assertEquals(i.adjustment(el("tag", "input", "type", "text", "struct", Map.of("ro", 1))), ColdIntent.INCOMPATIBLE, "read-only");
        Map<String, Object> disabled = el("tag", "input", "type", "text", "struct", Map.of("dis", 1));
        Assert.assertTrue(Double.isFinite(i.adjustment(disabled)), "a disabled field stays in the ranking");
        Assert.assertTrue(i.typingBlocked(disabled), "if it ranks first the heal abstains instead of typing into a sibling");
        Assert.assertFalse(i.typingBlocked(el("tag", "input", "type", "text")));
        Assert.assertEquals(i.adjustment(el("tag", "input", "type", "checkbox")), ColdIntent.INCOMPATIBLE);
        Assert.assertEquals(i.adjustment(el("tag", "button")), ColdIntent.INCOMPATIBLE);
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "textarea"))));
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "div", "contenteditable", "true"))));
    }

    @Test
    public void payloadKindPrefersAMatchingField() {
        ColdIntent i = ColdIntent.parse(By.cssSelector("input.field"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, "email"));
        double email = i.adjustment(el("tag", "input", "type", "email"));
        double named = i.adjustment(el("tag", "input", "type", "text", "name", "contactEmail"));
        double plain = i.adjustment(el("tag", "input", "type", "text", "name", "city"));
        double phone = i.adjustment(el("tag", "input", "type", "tel"));
        Assert.assertTrue(email > plain && named > plain, email + " / " + named + " / " + plain);
        Assert.assertTrue(phone < plain, "a field typed for another kind of value: " + phone);
    }

    @Test
    public void passwordKindComesFromTheNamesNotTheValue() {
        ColdIntent i = ColdIntent.parse(By.id("loginPwd"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, "text"));
        Assert.assertEquals(i.effectivePayloadKind(), "password");
        Assert.assertTrue(i.adjustment(el("tag", "input", "type", "password")) > i.adjustment(el("tag", "input", "type", "email")));
    }

    @Test
    public void selectByTextPrefersTheDropdownThatOffersTheOption() {
        ColdIntent i = ColdIntent.parse(By.id("country"), "selectDropdownByText", Map.of(ColdIntent.OPTION_TEXT, "Canada"));
        double has = i.adjustment(el("tag", "select", "struct", Map.of("opts", "Egypt\nCanada\nFrance")));
        double lacks = i.adjustment(el("tag", "select", "struct", Map.of("opts", "Red\nGreen")));
        double unknown = i.adjustment(el("tag", "select"));
        Assert.assertTrue(has > unknown && unknown > lacks, has + " / " + unknown + " / " + lacks);
        Assert.assertEquals(i.adjustment(el("tag", "div", "role", "listbox")), ColdIntent.INCOMPATIBLE, "Select works on <select> only");
    }

    @Test
    public void stateAttributeAndClickRules() {
        ColdIntent sel = parse(By.id("remember"), "isElementSelected");
        Assert.assertEquals(sel.adjustment(el("tag", "div")), ColdIntent.INCOMPATIBLE);
        Assert.assertTrue(Double.isFinite(sel.adjustment(el("tag", "input", "type", "checkbox"))));
        Assert.assertEquals(sel.adjustment(el("tag", "div", "role", "switch")), ColdIntent.INCOMPATIBLE, "isSelected() is false on ARIA widgets");
        Assert.assertEquals(sel.adjustment(el("tag", "div", "role", "checkbox")), ColdIntent.INCOMPATIBLE);
        Assert.assertTrue(Double.isFinite(sel.adjustment(el("tag", "option"))));
        Assert.assertTrue(Double.isFinite(sel.adjustment(el("tag", "input", "type", "radio"))));

        ColdIntent en = parse(By.id("save"), "isElementEnabled");
        Assert.assertEquals(en.adjustment(el("tag", "span")), ColdIntent.INCOMPATIBLE);
        Assert.assertTrue(Double.isFinite(en.adjustment(el("tag", "button"))));

        ColdIntent href = ColdIntent.parse(By.id("docs"), "getAttributeValue", Map.of(ColdIntent.ATTRIBUTE, "href"));
        Assert.assertEquals(href.adjustment(el("tag", "span")), ColdIntent.INCOMPATIBLE);
        Assert.assertTrue(Double.isFinite(href.adjustment(el("tag", "a", "href", "/docs"))));

        ColdIntent click = parse(By.id("buy"), "clickOnElement");
        Assert.assertTrue(click.adjustment(el("tag", "button")) > click.adjustment(el("tag", "div")), "interactive targets first");
    }

    // ───────────── context enrichment ─────────────

    @Test
    public void enrichAddsOneFieldCallerAndFrameAndKeepsTheDeadline() {
        HealingContext ctx = HealingContext.of(null, null, By.id("a"), "clickOnElement", 10_000L,
                Map.of(ColdIntent.CARRIER_KEY, Boolean.TRUE, ColdIntent.OPTION_TEXT, "Yes"));
        HealingRequest req = new HealingRequest(null, By.id("a"), new StackTraceElement[0], "clickOnElement",
                "clickSaveButton", "saveButton", "a", null);
        HealingContext out = ColdIntent.enrich(ctx, req);
        Assert.assertEquals(out.deadlineMillis(), ctx.deadlineMillis());
        Assert.assertEquals(out.metadata().get(ColdIntent.FIELD), "saveButton");
        Assert.assertEquals(out.metadata().get(ColdIntent.CALLER), "clickSaveButton");
        Assert.assertEquals(out.metadata().get(ColdIntent.OPTION_TEXT), "Yes", "call-site intent is kept");
        ColdIntent i = ColdIntent.parse(By.id("a"), "clickOnElement", out.metadata());
        Assert.assertEquals(i.field, "saveButton");
    }

    // ───────────── audit fixes (b89d399 hardening) ─────────────

    @Test
    public void agreementNeverTakesTheSiblingOfADeletedTarget() {
        Assert.assertTrue(parse(By.id("billing-address"), "sendData").siblingSwap(el("tag", "input", "id", "shipping-address")));
        Assert.assertTrue(parse(By.id("old-password"), "sendData").siblingSwap(el("tag", "input", "id", "new-password")));
        Assert.assertTrue(parse(By.id("start-date"), "sendData").siblingSwap(el("tag", "input", "id", "end-date")));
        Assert.assertTrue(parse(By.id("address-line1"), "sendData").siblingSwap(el("tag", "input", "id", "address-line2")), "ordinal");
        Assert.assertTrue(parse(By.id("confirm-password"), "sendData").siblingSwap(el("tag", "input", "id", "password")), "qualifier lost");
        Assert.assertTrue(parse(By.id("min-price"), "sendData").siblingSwap(el("tag", "input", "name", "maxPrice")));
        Assert.assertTrue(parse(By.id("login-btn"), "clickOnElement").siblingSwap(el("tag", "button", "id", "logout-btn")));
        // genuine renames
        Assert.assertFalse(parse(By.id("textarea-field"), "sendData").siblingSwap(el("tag", "textarea", "id", "textarea-input")), "role words only");
        Assert.assertFalse(parse(By.id("main-page-title"), "getText").siblingSwap(el("tag", "h1", "class", "page-title")), "non-qualifier dropped");
        Assert.assertFalse(parse(By.id("submit-form-button"), "clickOnElement").siblingSwap(el("tag", "button", "id", "form-submit-btn")), "reordered");
        Assert.assertFalse(parse(By.id("radio-option-firefox"), "clickOnElement").siblingSwap(el("tag", "input", "id", "radio-firefox")));
    }

    @Test
    public void typingKeepsRichEditorsFileInputsAndTextFieldsForAnyValueKind() {
        ColdIntent i = parse(By.id("x"), "sendData");
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "div", "contenteditable", "plaintext-only"))));
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "div", "role", "textbox"))));
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "div", "role", "searchbox"))));
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "input", "type", "file"))), "sendKeys(path) uploads");
        for (String kind : new String[]{"number", "phone", "date", "email", "url"}) {
            ColdIntent k = ColdIntent.parse(By.id("x"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, kind));
            double text = k.adjustment(el("tag", "input", "type", "text"));
            Assert.assertTrue(Double.isFinite(text) && text >= 0.0, kind + " never drops or penalises type=text: " + text);
        }
        ColdIntent digits = ColdIntent.parse(By.id("x"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, "number"));
        Assert.assertTrue(digits.adjustment(el("tag", "input", "type", "tel")) > 0, "a digits-only phone number fits type=tel");
    }

    @Test
    public void cssModuleAndCssInJsHashesNeverBecomeWords() {
        ColdIntent mod = parse(By.cssSelector(".Header_nav__x8k2m > button:nth-child(2)"), "clickOnElement");
        Assert.assertEquals(mod.ancestorWords, List.of("header", "nav"), mod.toString());
        Assert.assertTrue(mod.positional);
        ColdIntent sc = parse(By.cssSelector("div.sc-bdVaJa [data-testid='checkout-button']"), "clickOnElement");
        Assert.assertTrue(sc.informative(), sc.toString());
        Assert.assertTrue(sc.ancestorWords.isEmpty(), "styled-components hash is not a container word: " + sc.ancestorWords);
        Assert.assertEquals(ColdIntent.words("Card_title__3kPq9 css-1a2b3c sc-AxjAm"), List.of("card", "title"));
        Assert.assertEquals(ColdIntent.words("address-line2 h1 2fa"), List.of("address", "line", "fa"), "short real tokens stay");
    }

    @Test
    public void negatedPredicatesNeverBecomePositiveWords() {
        ColdIntent a = parse(By.xpath("//input[not(@type='hidden') and @name='email']"), "sendData");
        Assert.assertEquals(a.attrWords.keySet(), java.util.Set.of("name"), a.toString());
        ColdIntent b = parse(By.xpath("//button[not(contains(@class,'hidden'))][text()='Save']"), "clickOnElement");
        Assert.assertFalse(b.classWords.contains("hidden"), b.toString());
        Assert.assertEquals(b.textWords, List.of("save"));
        ColdIntent c = parse(By.cssSelector("input:not(.hidden):not([disabled])[name='query']"), "sendData");
        Assert.assertFalse(c.queryText().contains("hidden") || c.queryText().contains("disabled"), c.queryText());
    }

    @Test
    public void unicodeTextIsKept() {
        ColdIntent ar = parse(By.xpath("//button[text()='تسجيل الدخول']"), "clickOnElement");
        Assert.assertEquals(ar.textWords, List.of("تسجيل", "الدخول"));
        Assert.assertTrue(ar.informative());
        ColdIntent cjk = parse(By.linkText("登录"), "clickOnElement");
        Assert.assertEquals(cjk.textWords, List.of("登录"));
        Assert.assertEquals(parse(By.xpath("//a[.='Créer un compte']"), "clickOnElement").textWords, List.of("créer", "un", "compte"));
    }

    @Test
    public void dropdownWrappersAndSharedOptions() {
        ColdIntent i = ColdIntent.parse(By.id("country"), "selectDropdownByText", Map.of(ColdIntent.OPTION_TEXT, "Egypt"));
        Assert.assertTrue(Double.isFinite(i.adjustment(el("tag", "div", "struct", Map.of("isel", 1, "opts", "Egypt\nCanada")))),
                "a styled wrapper holding one native select is kept (the orchestrator bridges to it)");
        Assert.assertEquals(i.adjustment(el("tag", "div", "struct", Map.of("isel", 2))), ColdIntent.INCOMPATIBLE);
        double billing = i.adjustment(el("tag", "select", "id", "billing-country", "struct", Map.of("opts", "Egypt\nFrance")));
        double shipping = i.adjustment(el("tag", "select", "id", "shipping-country", "struct", Map.of("opts", "Egypt\nFrance")));
        Assert.assertEquals(billing, shipping, 1e-12, "a shared option is no evidence either way: locator words and the gate decide");
        ColdIntent click = parse(By.id("product-card"), "clickOnElement");
        Assert.assertTrue(Double.isFinite(click.adjustment(el("tag", "li"))), "a clickable card is never dropped");
    }

    @Test
    public void personalDataNeverEntersTheQuery() {
        Map<String, Object> meta = Map.of(ColdIntent.BDD_STEP, "When the user enters \"ali.hassan@company.com\" and 01012345678 in the billing email field",
                ColdIntent.OPTION_TEXT, "Ali Hassan");
        ColdIntent i = ColdIntent.parse(By.id("x9"), "sendData", meta);
        String q = i.queryText();
        for (String leak : new String[]{"ali", "hassan", "company", "01012345678"}) Assert.assertFalse(q.contains(leak), "'" + leak + "' in: " + q);
        Assert.assertTrue(q.contains("billing") && q.contains("email"), q);
        String shown = i.toString();
        for (String leak : new String[]{"ali", "hassan", "company", "billing"}) Assert.assertFalse(shown.contains(leak), "'" + leak + "' in toString: " + shown);
    }
    // ───────────── coverage of the QA design (mock-based, no browser) ─────────────

    private static final double EPS = 1e-9;

    /**
     * A user page object (outside the framework package, so the source-location resolver reads it) whose call site uses a declared
     * By variable: the line is looked up, not hard-coded.
     */
    private static StackTraceElement pageObjectCallSite() throws java.io.IOException {
        List<String> lines = java.nio.file.Files.readAllLines(java.nio.file.Paths.get("src/test/java/Pages/DragDropPage.java"));
        for (int n = 0; n < lines.size(); n++) {
            if (lines.get(n).contains("getText(headerLocator)")) return new StackTraceElement("Pages.DragDropPage", "getHeader", "DragDropPage.java", n + 1);
        }
        throw new AssertionError("call site not found in the page object");
    }

    @Test
    public void apiSurfaceIsNotWidened() throws Exception {
        for (Class<?> c : new Class<?>[]{ColdIntent.class, Class.forName("Ellithium.Utilities.interactions.CallSiteIntent")}) {
            Assert.assertFalse(java.lang.reflect.Modifier.isPublic(c.getModifiers()), c + " must be package-private");
            Assert.assertFalse(java.lang.reflect.Modifier.isProtected(c.getModifiers()), c + " must be package-private");
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals("toString") && m.getParameterCount() == 0) continue;
                Assert.assertFalse(java.lang.reflect.Modifier.isPublic(m.getModifiers()) || java.lang.reflect.Modifier.isProtected(m.getModifiers()),
                        "exposed: " + m);
            }
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                Assert.assertFalse(java.lang.reflect.Modifier.isPublic(f.getModifiers()) || java.lang.reflect.Modifier.isProtected(f.getModifiers()),
                        "exposed: " + f);
            }
        }
        String[][] added = {
                {"Ellithium.Utilities.interactions.BaseActions", "stateQueryOrDefault"},
                {"Ellithium.Utilities.interactions.ElementActions", "nativeSelectable"},
                {"Ellithium.core.ai.healing.HealingOrchestrator", "resolveEnablableControl"},
                {"Ellithium.core.ai.healing.HealingOrchestrator", "freshContext"},
                {"Ellithium.core.ai.healing.EnsembleHealer", "queryAndEmbedText"},
                {"Ellithium.core.ai.healing.EnsembleHealer", "coldAccept"},
                {"Ellithium.core.ai.healing.EnsembleHealer", "coldRescueDelta"},
                {"Ellithium.core.ai.healing.EnsembleHealer", "coldScanCandidates"},
                {"Ellithium.core.ai.scoring.LocatorMutationEngine", "keepsWholeValue"},
                {"Ellithium.core.ai.scoring.LocatorMutationEngine", "valueTokens"},
                {"Ellithium.core.ai.scoring.LocatorMutationEngine", "withModuleClassPrefixes"},
                {"Ellithium.core.ai.scoring.LocatorMutationEngine", "isBuildHash"}};
        for (String[] cm : added) {
            boolean found = false;
            for (java.lang.reflect.Method m : Class.forName(cm[0]).getDeclaredMethods()) {
                if (!m.getName().equals(cm[1])) continue;
                found = true;
                Assert.assertFalse(java.lang.reflect.Modifier.isPublic(m.getModifiers()) || java.lang.reflect.Modifier.isProtected(m.getModifiers()),
                        "new member must not be API: " + m);
            }
            Assert.assertTrue(found, "expected member missing: " + cm[0] + "." + cm[1]);
        }
    }

    @Test
    public void warmQueryIsByteIdenticalAndCarriesNoIntent() {
        Ellithium.core.ai.models.ElementFingerprint baseline = org.mockito.Mockito.mock(Ellithium.core.ai.models.ElementFingerprint.class);
        HealingContext ctx = HealingContext.of(null, null, By.id("country"), "selectDropdownByText", 10_000L,
                Map.of(ColdIntent.CARRIER_KEY, Boolean.TRUE, ColdIntent.OPTION_TEXT, "Canada", ColdIntent.FIELD, "countrySelect",
                        ColdIntent.BDD_STEP, "When the user picks a country"));
        String[] warm = HealingContext.getWith(ctx, () -> EnsembleHealer.queryAndEmbedText(By.id("country"), "selectDropdownByText", "country", "chooseCountry", baseline));
        String expected = Ellithium.core.ai.scoring.SemanticQueryBuilder.buildFromContext("selectDropdownByText", "country", "chooseCountry", baseline);
        Assert.assertEquals(warm[0], expected, "warm query is the base formula, byte for byte");
        Assert.assertSame(warm[1], warm[0], "warm embedded text is the query itself");
        Assert.assertFalse(warm[0].toLowerCase(java.util.Locale.ROOT).contains("canada"));

        String[] cold = HealingContext.getWith(ctx, () -> EnsembleHealer.queryAndEmbedText(By.id("country"), "selectDropdownByText", "country", "chooseCountry", null));
        Assert.assertFalse(cold[0].toLowerCase(java.util.Locale.ROOT).contains("canada"), "the recorded cold query never holds the option text");
        Assert.assertEquals(cold[1], cold[0] + " canada", "the option words are embedded only");

        String[] testCaller = EnsembleHealer.queryAndEmbedText(By.cssSelector("[data-title='Services']"), "findElement", "x", "testOrderRegression", null);
        for (String w : new String[]{"test", "order", "regression"}) {
            Assert.assertFalse(List.of(testCaller[0].split(" ")).contains(w), "the raw caller method never reaches the cold query: " + testCaller[0]);
        }
        Assert.assertTrue(testCaller[0].endsWith("services"), testCaller[0]);
    }

    @Test
    public void orchestratorBindsAFreshContextOnlyForNoContextOrAnIntentCarrier() {
        HealingRequest req = new HealingRequest(null, By.id("a"), new StackTraceElement[0], "clickOnElement", "m", "f", "a", null);
        long t0 = System.currentTimeMillis();
        HealingContext none = HealingOrchestrator.freshContext(null, req, 15_000L);
        Assert.assertNotNull(none);
        Assert.assertTrue(none.metadata().isEmpty());
        Assert.assertTrue(none.deadlineMillis() >= t0 + 15_000L && none.deadlineMillis() <= System.currentTimeMillis() + 15_000L, "deadline = now + timeout");
        Assert.assertEquals(none.brokenLocator(), By.id("a"));

        HealingContext carrier = HealingContext.of(null, null, By.id("a"), "clickOnElement", 0L, Map.of(ColdIntent.CARRIER_KEY, Boolean.TRUE, ColdIntent.OPTION_TEXT, "X"));
        HealingContext fresh = HealingOrchestrator.freshContext(carrier, req, 15_000L);
        Assert.assertNotNull(fresh, "an intent carrier is not a heal in progress");
        Assert.assertNotSame(fresh, carrier);
        Assert.assertEquals(fresh.metadata(), Map.of(ColdIntent.OPTION_TEXT, "X"),
                "the intent moves into the fresh context; the carrier mark does not (the fresh context IS a heal in progress)");
        Assert.assertNull(HealingOrchestrator.freshContext(fresh, req, 15_000L), "so a nested lookup runs inside it");
        Assert.assertTrue(fresh.deadlineMillis() >= t0 + 15_000L);

        HealingContext inProgress = HealingContext.of(req, 15_000L);
        Assert.assertNull(HealingOrchestrator.freshContext(inProgress, req, 15_000L), "a heal in progress is never replaced");
    }

    @Test
    public void enrichPrefersTheDeclaredFieldAndKeepsCallerAndDeadline() throws Exception {
        StackTraceElement site = pageObjectCallSite();
        HealingContext ctx = HealingContext.of(null, null, By.id("a"), "clickOnElement", 10_000L, Map.of(ColdIntent.CALLER, "existingCaller"));
        HealingRequest req = new HealingRequest(null, By.id("a"), new StackTraceElement[]{site}, "clickOnElement", "clickLogin", "fieldFromActions", "a", null);
        HealingContext out = ColdIntent.enrich(ctx, req);
        Assert.assertEquals(out.metadata().get(ColdIntent.FIELD), "headerLocator", "the declared By variable wins over the action layer's guess");
        Assert.assertEquals(out.metadata().get(ColdIntent.CALLER), "existingCaller", "an existing caller is never overwritten");
        Assert.assertEquals(out.deadlineMillis(), ctx.deadlineMillis());
        Assert.expectThrows(UnsupportedOperationException.class, () -> out.metadata().put("x", 1));

        HealingRequest unknown = new HealingRequest(null, By.id("a"), new StackTraceElement[0], "clickOnElement", "unknown", null, "a", null);
        HealingContext u = ColdIntent.enrich(HealingContext.of(null, null, By.id("a"), "clickOnElement", 0L, Map.of()), unknown);
        Assert.assertFalse(u.metadata().containsKey(ColdIntent.CALLER), "'unknown' is never a caller");
        Assert.assertFalse(u.metadata().containsKey(ColdIntent.FIELD));
    }

    private static Ellithium.core.ai.models.HealingHints hintsWith(Object... elementEvidence) {
        Ellithium.core.ai.models.HealingHints h = new Ellithium.core.ai.models.HealingHints();
        for (int k = 0; k < elementEvidence.length; k += 2) {
            h.add((org.openqa.selenium.WebElement) elementEvidence[k], null, 0.0, (String) elementEvidence[k + 1], 1);
        }
        return h;
    }

    @Test
    public void duplicateCopiesOfOneElementCollapse() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        Assert.assertTrue(EnsembleHealer.firstOfPath(seen, el("idxpath", "/x")));
        Assert.assertFalse(EnsembleHealer.firstOfPath(seen, el("idxpath", "/x")), "a second copy of the same element is dropped");
        Assert.assertTrue(EnsembleHealer.firstOfPath(seen, el("idxpath", "")), "blank paths are never collapsed");
        Assert.assertTrue(EnsembleHealer.firstOfPath(seen, el("idxpath", "")));
        Assert.assertTrue(EnsembleHealer.firstOfPath(seen, el("tag", "div")));
        Assert.assertTrue(EnsembleHealer.firstOfPath(seen, null));
    }

    @Test
    public void agreementOnlyAcceptIsGone() {
        for (java.lang.reflect.Method m : EnsembleHealer.class.getDeclaredMethods()) {
            Assert.assertFalse(m.getName().equals("coldCorroborated") || m.getName().equals("coldProposalPaths") || m.getName().equals("coldReportedScore"),
                    "agreement-only accepts were removed: " + m);
        }
        for (java.lang.reflect.Field f : EnsembleHealer.class.getDeclaredFields()) {
            Assert.assertNotEquals(f.getName(), "COLD_AGREEMENT_COSINE_FLOOR");
        }
        for (java.lang.reflect.Method m : EnsembleHealer.class.getDeclaredMethods()) {
            if (m.getName().equals("coldAccept")) Assert.assertEquals(m.getParameterCount(), 3, "the gate decides alone: (intent, top1, gate decision)");
        }
    }

    @Test
    public void strategyRescueTwoSignalBoundaries() {
        ColdIntent i = parse(By.id("radio-option-firefox"), "clickOnElement");
        Map<String, Object> a = el("tag", "input", "id", "radio-firefox");
        Assert.assertEquals(EnsembleHealer.GATE_STRATEGY_MIN, 0.75, 0.0);
        Assert.assertEquals(EnsembleHealer.GATE_RESCUE_COSINE_FLOOR, 0.50, 0.0, "Rule 4");
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.75, 0.50, 0.30, a), 0.325, 1e-12, "(0.75 + 0.50) / 2 - 0.30");
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.749, 0.50, 0.30, a), 0.0, 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.75, 0.499, 0.30, a), 0.0, 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, Double.NaN, 0.9, 0.30, a), 0.0, 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 1.0, 0.9, 0.99, a), 0.0, 0.0, "never lowers a rank");
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(null, 1.0, 0.9, 0.3, a), 0.0, 0.0, "warm: no cold rescue");
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(parse(By.xpath("(//input)[2]"), "clickOnElement"), 1.0, 0.9, 0.3, a), 0.0, 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(parse(By.id("old-password"), "sendData"), 1.0, 0.9, 0.3,
                el("tag", "input", "id", "new-password")), 0.0, 0.0, "sibling");
    }

    @Test
    public void acceptanceAbstainsOnDisabledTopAndUninformativeLocators() {
        ColdIntent typing = ColdIntent.parse(By.id("email"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, "email"));
        Assert.assertFalse(parse(By.id("email"), "sendData").informative(), "one word alone is below the fitted floor");
        Assert.assertTrue(typing.informative(), "the typed e-mail address names the field");
        Map<String, Object> disabled = el("tag", "input", "type", "email", "struct", Map.of("dis", 1));
        Map<String, Object> enabled = el("tag", "input", "type", "email");
        Assert.assertFalse(EnsembleHealer.coldAccept(typing, disabled, true), "disabled top: abstain even when the gate says yes");
        Assert.assertTrue(EnsembleHealer.coldAccept(typing, enabled, true));
        Assert.assertFalse(EnsembleHealer.coldAccept(typing, enabled, false), "no agreement-only path: the gate alone accepts");
        Assert.assertFalse(EnsembleHealer.coldAccept(parse(By.xpath("(//button)[3]"), "clickOnElement"), el("tag", "button"), true));
        Assert.assertTrue(EnsembleHealer.coldAccept(parse(By.id("save-button"), "clickOnElement"), el("tag", "button", "struct", Map.of("dis", 1)), true),
                "a disabled-field rule never applies to clicks");
        Assert.assertFalse(EnsembleHealer.coldAccept(parse(By.id("billing-address"), "sendData"), el("tag", "input", "id", "shipping-address"), true),
                "a sibling of the missing target is never accepted, whatever its score");
        for (boolean g : new boolean[]{true, false}) {
            Assert.assertEquals(EnsembleHealer.coldAccept(null, disabled, g), g, "warm: exactly the gate's decision");
            Assert.assertEquals(EnsembleHealer.coldAccept(null, el("tag", "input", "id", "shipping-address"), g), g);
        }
    }

    @Test
    public void coldGateSitsAboveTheConfiguredOperatingPoint() {
        Assert.assertEquals(EnsembleHealer.COLD_MIN_SCORE, 0.80, 0.0, "the fitted cold score floor");
        Assert.assertEquals(EnsembleHealer.COLD_MIN_MARGIN, 0.06, 0.0, "the fitted cold margin floor");
        Assert.assertTrue(EnsembleHealer.COLD_MIN_SCORE >= 0.62 && EnsembleHealer.COLD_MIN_SCORE >= 0.70,
                "above both the benchmark and the shipped similarity floor: Tier 2 never vetoes a cold accept");
        Assert.assertEquals(ColdIntent.INFORMATIVE_LOCATOR, 0.6, 0.0);
    }

    @Test
    public void informativenessExactValues() {
        Assert.assertEquals(parse(By.id("login"), "clickOnElement").locatorInformativeness(), 0.5, 1e-12);
        Assert.assertFalse(parse(By.id("login"), "clickOnElement").informative(), "0.5 < the fitted floor 0.6");
        Assert.assertTrue(ColdIntent.parse(By.id("login"), "clickOnElement", Map.of(ColdIntent.FIELD, "loginButton")).informative(), "a field name adds context");
        Assert.assertFalse(ColdIntent.parse(By.id("x"), "sendData", Map.of(ColdIntent.PAYLOAD_KIND, "text")).informative(), "plain text names no field");
        Assert.assertEquals(parse(By.cssSelector("[rel='login']"), "clickOnElement").locatorInformativeness(), 0.3, 1e-12);
        Assert.assertEquals(parse(By.className("login"), "clickOnElement").locatorInformativeness(), 0.2, 1e-12);
        Assert.assertEquals(parse(By.cssSelector(".login.panel"), "clickOnElement").locatorInformativeness(), 0.4, 1e-12);
        Assert.assertFalse(parse(By.cssSelector(".login.panel"), "clickOnElement").informative());
        Assert.assertEquals(parse(By.cssSelector("[data-testid='login']:nth-child(2)"), "clickOnElement").locatorInformativeness(), 0.25, 1e-12);
        Assert.assertEquals(parse(By.id("submit-order-now"), "clickOnElement").locatorInformativeness(), 1.0, 1e-12, "capped");
        Assert.assertEquals(ColdIntent.parse(By.id("x9"), "clickOnElement", Map.of(ColdIntent.BDD_STEP, "When the user opens Settings")).contextInformativeness(), 0.25, 1e-12);
        Assert.assertEquals(ColdIntent.parse(By.id("x9"), "clickOnElement", Map.of(ColdIntent.FIELD, "settingsLink",
                ColdIntent.BDD_STEP, "When the user opens Settings")).contextInformativeness(), 0.75, 1e-12);
        Assert.assertEquals(ColdIntent.parse(By.id("x9"), "selectDropdownByValue", Map.of(ColdIntent.OPTION_VALUE, "EG")).contextInformativeness(), 1.0, 1e-12);
    }

    @Test
    public void malformedAndHostileLocatorsParseSafely() {
        By[] hostile = {By.cssSelector("input[name='q"), By.cssSelector("div:not("), By.xpath("//a[text()='x"), By.xpath("((("), By.id(""),
                By.cssSelector("a[title='<script>alert(1)</script>']"), By.xpath("//*[@id=\"unterminated]")};
        for (By b : hostile) {
            ColdIntent i = parse(b, "clickOnElement");
            for (String w : i.queryText().split(" ")) Assert.assertFalse(w.contains("<") || w.contains("'") || w.contains("\""), b + " -> " + w);
            Assert.assertTrue(i.locatorInformativeness() >= 0.0 && i.locatorInformativeness() <= 1.0);
        }
        ColdIntent nil = parse(null, "clickOnElement");
        Assert.assertEquals(nil.kind, ColdIntent.Kind.OTHER);
        Assert.assertEquals(nil.locatorInformativeness(), 0.0, 0.0);
        Assert.assertFalse(nil.informative());
        String huge = ".a" + "b".repeat(9_998);
        long t = System.nanoTime();
        parse(By.cssSelector(huge + " > " + huge), "clickOnElement");
        Assert.assertTrue(System.nanoTime() - t < 200_000_000L, "a 20k-character selector parses in under 200 ms");
    }

    @Test
    public void hashDetectorsAgreeAcrossPackages() throws Exception {
        java.lang.reflect.Method other = Class.forName("Ellithium.core.ai.scoring.LocatorMutationEngine").getDeclaredMethod("isBuildHash", String.class);
        other.setAccessible(true);
        String[] fixed = {"abc", "h1", "abcd", "line2", "2fa", "myFirstName", "Header", "x8k2m", "1a2b3c", "bdVaJa", null, "",
                "macOS", "myAPI", "getURL", "iPhone"};
        boolean[] want = {false, false, false, false, false, false, false, true, true, true, false, false, false, false, false, false};
        java.util.Random rnd = new java.util.Random(36);
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        for (int k = 0; k < fixed.length + 10_000; k++) {
            String seg;
            if (k < fixed.length) seg = fixed[k];
            else { StringBuilder sb = new StringBuilder(); for (int n = 1 + rnd.nextInt(12); n > 0; n--) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length()))); seg = sb.toString(); }
            boolean mine = ColdIntent.isHashLike(seg), theirs = (boolean) other.invoke(null, seg);
            Assert.assertEquals(mine, theirs, "detectors disagree on " + seg);
            if (k < fixed.length) Assert.assertEquals(mine, want[k], "isHashLike(" + seg + ")");
        }
    }

    @Test
    public void bddStepIsClearedWhenTheScenarioFinishes() throws Exception {
        Ellithium.core.ai.reporting.BddStepContext.set("When the user clicks Checkout");
        Assert.assertNotNull(Ellithium.core.ai.reporting.BddStepContext.current());
        Object listener = Class.forName("Ellithium.core.execution.listener.CucumberListener").getDeclaredConstructor().newInstance();
        java.lang.reflect.Method finished = listener.getClass().getDeclaredMethod("testFinishedHandler", io.cucumber.plugin.event.TestCaseFinished.class);
        finished.setAccessible(true);
        try {
            finished.invoke(listener, org.mockito.Mockito.mock(io.cucumber.plugin.event.TestCaseFinished.class));
        } catch (java.lang.reflect.InvocationTargetException ignored) {
            // the rest of the handler needs a real scenario; the step context is cleared first
        }
        Assert.assertNull(Ellithium.core.ai.reporting.BddStepContext.current(), "no step text survives into the next test on this thread");
    }

    @Test
    public void abstentionsNeverBecomeHardNegatives() {
        String test = "ColdIntentTest.abstention-" + System.nanoTime();
        Ellithium.core.ai.HealingTelemetryStore.setCurrentTest(test);
        try {
            Ellithium.core.ai.HealingTelemetryStore.record(2, "By.id: billing-address", null, 0.0, false);
            Ellithium.core.ai.HealingTelemetryStore.record(1, "By.id: billing-address", null, 0.0, false);
            Assert.assertEquals(Ellithium.core.ai.HealingTelemetryStore.markTestFailed(test), 0, "no used heal, nothing to blame");
            Assert.assertFalse(Ellithium.core.ai.HardNegativeStore.isHardNegative("By.id: billing-address", "By.id: shipping-address"));
        } finally {
            Ellithium.core.ai.HealingTelemetryStore.clearCurrentTest();
        }
    }
    // ───────────── cold query hygiene, alignment, widget and landmark signals ─────────────

    @Test
    public void aSingleMeaningfulWordIsNeverDilutedByCallSiteNames() {
        Map<String, Object> noisy = Map.of(ColdIntent.CALLER, "testOrderRegression", ColdIntent.FIELD, "brokenBy");
        ColdIntent one = ColdIntent.parse(By.cssSelector("[data-title='Services']"), "findElement", noisy);
        Assert.assertEquals(one.queryText(), "services", "code names never dilute a locator that names its target");
        ColdIntent stepped = ColdIntent.parse(By.cssSelector("[data-title='Services']"), "findElement",
                Map.of(ColdIntent.BDD_STEP, "When the user runs the regression"));
        Assert.assertEquals(stepped.queryText(), "services", "a scenario-level step never dilutes a single meaningful word");
        Assert.assertEquals(one.lexicalTokens(), java.util.Set.of("services"));
        ColdIntent none = ColdIntent.parse(By.xpath("(//button)[2]"), "clickOnElement",
                Map.of(ColdIntent.CALLER, "verifyCheckoutTargetLocator", ColdIntent.FIELD, "placeOrderBy"));
        Assert.assertEquals(none.queryText(), "place order checkout", "names only stand in when the locator names nothing");
        Assert.assertEquals(ColdIntent.parse(By.xpath("(//button)[2]"), "clickOnElement",
                Map.of(ColdIntent.CALLER, "findTarget", ColdIntent.FIELD, "brokenLocator")).contextInformativeness(), 0.0, 0.0,
                "pure code vocabulary is no context: the informativeness gate still fires");
    }

    @Test
    public void testCodeNeverBecomesCallSiteContext() {
        Assert.assertTrue(ColdIntent.isTestCode("eval.CheckoutDriftTest", "anything"));
        Assert.assertTrue(ColdIntent.isTestCode("com.shop.LoginSteps", "userLogsIn"));
        Assert.assertTrue(ColdIntent.isTestCode("com.shop.CartIT$Inner", "x"));
        Assert.assertTrue(ColdIntent.isTestCode("com.shop.Pages", "testPlaceOrder"));
        Assert.assertFalse(ColdIntent.isTestCode("com.shop.pages.CheckoutPage", "clickPlaceOrder"));
        Assert.assertFalse(ColdIntent.isTestCode("com.shop.pages.Contest", "testimonials"), "a word that merely starts with 'test'");
        StackTraceElement testFrame = new StackTraceElement("com.shop.CheckoutRegressionTest", "testOrderRegression", "CheckoutRegressionTest.java", 10);
        HealingRequest req = new HealingRequest(null, By.id("a"), new StackTraceElement[]{testFrame}, "clickOnElement", "testOrderRegression", null, "a", null);
        HealingContext out = ColdIntent.enrich(HealingContext.of(null, null, By.id("a"), "clickOnElement", 0L,
                Map.of(ColdIntent.CALLER, "testOrderRegression")), req);
        Assert.assertFalse(out.metadata().containsKey(ColdIntent.CALLER), "the action layer's caller is dropped when it is test code");
        StackTraceElement pageFrame = new StackTraceElement("com.shop.pages.CheckoutPage", "clickPlaceOrder", "CheckoutPage.java", 10);
        HealingRequest page = new HealingRequest(null, By.id("a"), new StackTraceElement[]{pageFrame}, "clickOnElement", "clickPlaceOrder", null, "a", null);
        Assert.assertEquals(ColdIntent.enrich(HealingContext.of(null, null, By.id("a"), "clickOnElement", 0L, Map.of()), page)
                .metadata().get(ColdIntent.CALLER), "clickPlaceOrder", "a page-object method stays context");
    }

    @Test
    public void widgetWordsBecomeARolePreferenceNotQueryText() {
        ColdIntent tab = parse(By.cssSelector("[data-tabid='tabBarItem-SERVICES']"), "clickOnElement");
        Assert.assertEquals(tab.coreWords(), List.of("services"));
        Assert.assertEquals(tab.widgetWords(), List.of("tab", "bar", "item"));
        Assert.assertEquals(tab.queryText(), "services");
        Assert.assertEquals(tab.widgetFit("a", null, "tab"), 1.0, 0.0);
        Assert.assertEquals(tab.widgetFit("div", null, null), 0.0, 0.0);
        ColdIntent search = parse(By.cssSelector("[data-testid='search-submit-button']"), "clickOnElement");
        Assert.assertEquals(search.queryText(), "search");
        Assert.assertEquals(search.widgetFit("button", null, null), 1.0, 0.0);
        Assert.assertEquals(search.widgetFit("input", "submit", null), 1.0, 0.0);
        Assert.assertEquals(parse(By.id("submit"), "clickOnElement").coreWords(), List.of("submit"), "only widget words: they stay the query");
        Assert.assertEquals(parse(By.id("save-order"), "clickOnElement").widgetFit("button", null, null), 0.0, 0.0, "no widget word, no preference");
    }

    @Test
    public void visibleTextNoLongerMovesTheColdScore() {
        // measured: an alignment bonus rewarded look-alikes showing the same words when the target is gone (removed by the cold fit)
        ColdIntent skip = parse(By.cssSelector("[data-hook='skip-to-content']"), "clickOnElement");
        Assert.assertEquals(skip.adjustment(el("tag", "a", "text", "Skip to content")), skip.adjustment(el("tag", "a", "text", "Your Data Rights")), 0.0);
    }

    @Test
    public void landmarkWordsSeparateHeaderAndFooterTwins() {
        ColdIntent header = parse(By.cssSelector("[data-testid='help-center-header-nav-menu-button']"), "clickOnElement");
        Assert.assertEquals(header.landmarkFit(el("landmark", "banner")), 1.0, 0.0);
        Assert.assertEquals(header.landmarkFit(el("landmark", "contentinfo")), -1.0, 0.0, "the opposite page region");
        Assert.assertEquals(header.landmarkFit(el("landmark", "navigation")), 1.0, 0.0, "the locator also names nav");
        Assert.assertEquals(parse(By.id("header-logo"), "clickOnElement").landmarkFit(el("landmark", "navigation")), 0.0, 0.0,
                "nearest landmark only: a nav inside the header is neither the header nor its opposite");
        Assert.assertEquals(header.landmarkFit(el("tag", "a")), 0.0, 0.0);
        ColdIntent dept = parse(By.id("header__departments-title"), "findElement");
        double inHeader = dept.adjustment(el("tag", "h3", "text", "Departments", "landmark", "banner"));
        double inFooter = dept.adjustment(el("tag", "h3", "text", "Departments", "landmark", "contentinfo"));
        Assert.assertEquals(inHeader - inFooter, 2 * ColdIntent.LANDMARK_WEIGHT, 1e-12, "same text: the region named by the locator wins");
        Assert.assertEquals(parse(By.id("footer-privacy"), "clickOnElement").landmarkFit(el("landmark", "banner")), -1.0, 0.0);
        Assert.assertEquals(parse(By.id("privacy"), "clickOnElement").landmarkFit(el("landmark", "contentinfo")), 0.0, 0.0, "no landmark word");
    }
    // ───────────── self-review regressions ─────────────

    @Test
    public void joinedOrSplitWordsAreOneIdentityNotASibling() {
        Assert.assertFalse(parse(By.id("user-name"), "sendData").siblingSwap(el("tag", "input", "id", "username", "name", "user name")));
        Assert.assertFalse(parse(By.id("signIn"), "clickOnElement").siblingSwap(el("tag", "button", "id", "sign-in")));
        Assert.assertFalse(parse(By.id("user-email"), "sendData").siblingSwap(el("tag", "input", "id", "email")),
                "dropping a namespace prefix is a rename");
        Assert.assertTrue(parse(By.id("user-email"), "sendData").siblingSwap(el("tag", "input", "id", "admin-email")),
                "a content word replaced by another content word is still a sibling");
    }

    @Test
    public void landmarkWordsAreOrderIndependent() {
        ColdIntent mainHeader = parse(By.id("main-header-logo"), "clickOnElement");
        Assert.assertEquals(mainHeader.landmarkFit(el("landmark", "banner")), 1.0, 0.0, "header is named even after main");
        Assert.assertEquals(mainHeader.landmarkFit(el("landmark", "main")), 1.0, 0.0);
        Assert.assertEquals(mainHeader.landmarkFit(el("landmark", "contentinfo")), -1.0, 0.0);
        ColdIntent both = parse(By.id("header-footer-toggle"), "clickOnElement");
        Assert.assertEquals(both.landmarkFit(el("landmark", "contentinfo")), 1.0, 0.0, "a region the locator names is never 'opposite'");
    }

    @Test
    public void meaningfulNameWordsSurviveCodeVocabularyStripping() {
        ColdIntent i = ColdIntent.parse(By.xpath("(//a)[3]"), "clickOnElement",
                Map.of(ColdIntent.CALLER, "openSearchResults", ColdIntent.FIELD, "webSearchBoxLocator"));
        Assert.assertTrue(i.callerWords().containsAll(List.of("search", "results")), i.callerWords().toString());
        Assert.assertEquals(i.fieldWords(), List.of("web", "search"), "code vocabulary (locator) and noise (box) are stripped, meaning stays");
    }
    // ───────────── deep-review regressions ─────────────

    @Test
    public void btnIsAWidgetWordEvenThoughItIsNoise() {
        ColdIntent i = parse(By.id("search-btn"), "clickOnElement");
        Assert.assertEquals(i.coreWords(), List.of("search"));
        Assert.assertEquals(i.widgetWords(), List.of("btn"));
        Assert.assertEquals(i.widgetFit("button", null, null), 1.0, 0.0, "btn prefers a button");
    }

    @Test
    public void weakQualifiersOnlyMarkASiblingAgainstTheirPartner() {
        Assert.assertFalse(parse(By.id("sign-up-button"), "clickOnElement").siblingSwap(el("tag", "button", "id", "signup-btn")),
                "'up' is an ordinary word here");
        Assert.assertFalse(parse(By.id("go-to-cart"), "clickOnElement").siblingSwap(el("tag", "a", "id", "cart-link")));
        Assert.assertTrue(parse(By.id("date-from"), "sendData").siblingSwap(el("tag", "input", "id", "date-to")), "from -> to");
        Assert.assertTrue(parse(By.id("toggle-on"), "clickOnElement").siblingSwap(el("tag", "button", "id", "toggle-off")));
        Assert.assertTrue(parse(By.id("birth-day"), "sendData").siblingSwap(el("tag", "input", "id", "birth-month")));
        Assert.assertTrue(parse(By.id("billing-address"), "sendData").siblingSwap(el("tag", "input", "id", "shipping-address")), "strong qualifiers unchanged");
    }

    @Test
    public void realWordsAreNeverDroppedAsHashes() {
        Assert.assertEquals(ColdIntent.words("decade facade deface"), List.of("decade", "facade", "deface"), "hex letters without a digit are words");
        Assert.assertEquals(ColdIntent.words("3fa9c2e1 cafe"), List.of("cafe"), "a hex hash with digits is dropped");
        Assert.assertEquals(ColdIntent.words("Download for macOS"), List.of("download", "mac", "os"));
        Assert.assertEquals(ColdIntent.words("sc-bdVaJa"), List.of(), "styled-components hash");
        Assert.assertEquals(ColdIntent.words("x-bdVaJa-title"), List.of("title"), "mixed-case hash segment inside an identifier");
        Assert.assertTrue(parse(By.cssSelector("[data-testid='myAPI-key']"), "sendData").targetWords().containsAll(List.of("my", "api", "key")));
    }

    @Test
    public void aLabelStaysASelectionCandidate() {
        ColdIntent sel = parse(By.id("remember"), "isElementSelected");
        Assert.assertTrue(Double.isFinite(sel.adjustment(el("tag", "label", "text", "Remember me"))), "the orchestrator resolves a label to its control");
        Assert.assertEquals(sel.adjustment(el("tag", "div", "role", "checkbox")), ColdIntent.INCOMPATIBLE);
    }
    // ───────────── hostile-review regressions ─────────────

    private static ColdIntent locator(String id) { return parse(By.id(id), "sendData"); }

    @Test
    public void siblingGuardBlocksEveryQualifierPairInBothDirections() {
        String[][] pairs = {
                {"billing-address", "shipping-address"}, {"old-password", "new-password"}, {"current-password", "confirm-password"},
                {"min-price", "max-price"}, {"start-date", "end-date"}, {"date-from", "date-to"}, {"toggle-on", "toggle-off"},
                {"open-menu", "close-menu"}, {"add-item", "remove-item"}, {"save-draft", "cancel-draft"}, {"accept-terms", "reject-terms"},
                {"prev-page", "next-page"}, {"first-name", "last-name"}, {"primary-email", "secondary-email"},
                {"address-line1", "address-line2"}, {"step1-panel", "step2-panel"}, {"price-low", "price-high"},
                {"password", "confirm-password"}, {"birth-day", "birth-month"}, {"cat-list", "catalog-list"}};
        for (String[] p : pairs) {
            Assert.assertTrue(locator(p[0]).siblingSwap(el("tag", "input", "id", p[1])), p[0] + " -> " + p[1] + " must be blocked");
            Assert.assertTrue(locator(p[1]).siblingSwap(el("tag", "input", "id", p[0])), p[1] + " -> " + p[0] + " must be blocked");
        }
    }

    @Test
    public void siblingGuardAllowsRenamesOfTheSameIdentityInBothDirections() {
        String[][] pairs = {
                {"textarea-field", "textarea-input"}, {"sign-up-button", "signup-btn"}, {"user-name", "username"},
                {"email-addr", "email-address"}, {"submit-btn", "btn-submit"}, {"searchBox", "search_input"}, {"prev-page", "previous-page"}};
        for (String[] p : pairs) {
            Assert.assertFalse(locator(p[0]).siblingSwap(el("tag", "input", "id", p[1])), p[0] + " -> " + p[1] + " is the same identity");
            Assert.assertFalse(locator(p[1]).siblingSwap(el("tag", "input", "id", p[0])), p[1] + " -> " + p[0] + " is the same identity");
        }
        Assert.assertFalse(locator("go-to-cart").siblingSwap(el("tag", "a", "id", "cart-link")), "'to' is a function word here");
    }

    @Test
    public void parserSurvivesAdversarialRealWorldLocators() {
        String deepNot = "div" + ":not(.a)".repeat(300);
        String[] css = {"button.md\\:flex.hover\\:bg-blue-500", ".w-1\\/2 > a", "#foo\\.bar", "[xlink\\:href='#icon-search']",
                "div:has(> img) a:is(.x, .y):where(.z)", "li:nth-of-type(2n+1) > a", "[data-msg=\"User's 'primary' email\"]",
                "a[href^='/a'][href$='.pdf'][class*='btn'][rel~='next'][lang|='en']", deepNot, "[", "a[href='", "))((", "\u0627\u0644\u0628\u062d\u062b",
                "#\u691c\u7d22", "button[aria-label='\uD83D\uDED2 Cart']", ""};
        String[] xpath = {"(//div[@class='card'])[2]//button", "//button[text()=concat('It', \"'\", 's done')]",
                "//a[normalize-space(.)='Sign in']", "//label[contains(@class, 'x')]/following-sibling::input", "//td/ancestor::tr[1]/preceding::th",
                "(//a)[last()" + " ".repeat(5000), "//*[", "//div[@id='unclosed", "(((", "//a[" + "[".repeat(2000)};
        long t0 = System.nanoTime();
        for (String v : css) for (String action : new String[]{"clickOnElement", "sendData", "selectDropdownByText", "isElementEnabled"}) {
            ColdIntent i = ColdIntent.parse(By.cssSelector(v), action, Map.of());
            Assert.assertNotNull(i.queryText());
            Assert.assertFalse(Double.isNaN(i.adjustment(el("tag", "button", "text", "Search"))));
        }
        for (String v : xpath) Assert.assertNotNull(ColdIntent.parse(By.xpath(v), "clickOnElement", Map.of()).queryText());
        for (By b : new By[]{By.linkText("Sign in"), By.partialLinkText("Sign"), By.tagName("button"), By.className("btn-primary"),
                By.name("q"), By.id(""), By.cssSelector("  ")}) Assert.assertNotNull(ColdIntent.parse(b, "clickOnElement", Map.of()).queryText());
        Assert.assertTrue((System.nanoTime() - t0) / 1e9 < 2.0, "adversarial locators parse in linear time");
    }

    @Test
    public void escapedAndFunctionalSyntaxStillYieldsTheTargetWords() {
        Assert.assertTrue(parse(By.cssSelector("[xlink\\:href='#icon-search']"), "clickOnElement").targetWords().contains("search"),
                "an escaped attribute name keeps its value");
        Assert.assertTrue(parse(By.cssSelector("button.md\\:flex"), "clickOnElement").queryText().contains("flex"));
        ColdIntent concat = parse(By.xpath("//button[text()=concat('Order', \"'\", 's done')]"), "clickOnElement");
        Assert.assertTrue(concat.targetWords().containsAll(List.of("order", "done")), concat.targetWords().toString());
        Assert.assertTrue(parse(By.xpath("//a[normalize-space(.)='Sign in']"), "clickOnElement").targetWords().contains("sign"));
        ColdIntent group = parse(By.xpath("(//div[@class='card'])[2]//button[text()='Buy now']"), "clickOnElement");
        Assert.assertTrue(group.targetWords().containsAll(List.of("buy", "now")), "the target after a positional group keeps its words");
        Assert.assertTrue(group.informative(), "a position on the container does not make the target positional");
        Assert.assertFalse(parse(By.xpath("(//a)[2]"), "clickOnElement").informative(), "(//a)[2] addresses the target by position");
    }

    @Test
    public void composedAndDecomposedAccentsAreOneWord() {
        Assert.assertEquals(ColdIntent.words("Caf\u00e9 menu"), ColdIntent.words("Cafe\u0301 menu"));
        Assert.assertFalse(locator("caf\u00e9-name").siblingSwap(el("tag", "input", "id", "cafe\u0301-name")), "one identity in either form");
    }

    @Test
    public void randomLocatorsNeverThrowAndScoresStayBounded() {
        java.util.Random rnd = new java.util.Random(20261210L);
        String alphabet = "ab-_:.#[]()'\"=*^$~|>+ \\/@,1\u00e9\u0627\uD83D\uDED2";
        for (int k = 0; k < 4000; k++) {
            StringBuilder sb = new StringBuilder();
            int n = rnd.nextInt(60);
            for (int j = 0; j < n; j++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            String v = sb.toString();
            for (By b : new By[]{By.cssSelector(v), By.xpath(v), By.id(v), By.name(v)}) {
                ColdIntent i = ColdIntent.parse(b, k % 2 == 0 ? "sendData" : "clickOnElement", Map.of());
                Map<String, Object> cand = el("tag", "input", "id", v, "text", v, "struct", Map.of("lbl", v));
                double d = i.adjustment(cand);
                Assert.assertTrue(d == ColdIntent.INCOMPATIBLE || (Double.isFinite(d) && Math.abs(d) < 1.0), "bounded adjustment for " + v);
                Assert.assertEquals(ColdIntent.parse(b, k % 2 == 0 ? "sendData" : "clickOnElement", Map.of()).toString(), i.toString(), "deterministic");
            }
        }
    }

    @Test
    public void longStepTextWithoutAnAtSignIsStrippedInLinearTime() {
        String step = "I open the newsletter " + "x".repeat(200_000) + " then the \"secret\" button";
        long t0 = System.nanoTime();
        ColdIntent i = ColdIntent.parse(By.cssSelector("div > :nth-child(3)"), "clickOnElement", Map.of(ColdIntent.BDD_STEP, step));
        List<String> w = i.stepWords();                         // computed lazily: inside the timed block
        ColdIntent longLocator = ColdIntent.parse(By.xpath("//a[@id='" + "b".repeat(200_000) + "']"), "clickOnElement", Map.of());
        Assert.assertNotNull(longLocator.queryText());
        Assert.assertTrue((System.nanoTime() - t0) / 1e9 < 1.0, "bounded input, no quadratic backtracking");
        Assert.assertTrue(w.contains("newsletter") && !w.contains("secret"), w.toString().substring(0, 60));
        List<String> mail = ColdIntent.parse(By.id("x"), "clickOnElement",
                Map.of(ColdIntent.BDD_STEP, "I log in as login:jane.doe@example.org with \"hunter2\" and 4111 1111 1111 1111")).stepWords();
        for (String leak : List.of("jane", "doe", "example", "hunter", "4111")) Assert.assertFalse(mail.contains(leak), leak + " in " + mail);
        Assert.assertTrue(mail.contains("log"), mail.toString());
    }

    @Test
    public void nanSignalsNeverEnterTheColdRanking() {
        ColdIntent i = parse(By.id("place-order"), "clickOnElement");
        Map<String, Object> a = el("tag", "button", "id", "place-order-btn");
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.9, Double.NaN, 0.5, a), 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, Double.NaN, 0.9, 0.5, a), 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.9, 0.9, Double.NaN, a), 0.0);
        Assert.assertEquals(EnsembleHealer.coldRescueDelta(i, 0.9, 0.7, 0.5, a), 0.3, 1e-12, "(f2 + cos) / 2 - rankFused");
    }

    @Test
    public void contentEditableDescendantsAreTypingTargets() {
        ColdIntent typing = parse(By.id("editor-body"), "sendData");
        Assert.assertEquals(typing.adjustment(el("tag", "p", "text", "Hello")), ColdIntent.INCOMPATIBLE, "a plain paragraph is not editable");
        Assert.assertTrue(Double.isFinite(typing.adjustment(el("tag", "p", "text", "Hello", "struct", Map.of("ce", 1)))), "inside an editor it is");
        Assert.assertEquals(typing.adjustment(el("tag", "p", "struct", Map.of("ce", 1, "ro", 1))), ColdIntent.INCOMPATIBLE, "read-only still wins");
    }

    @Test
    public void contextToStringNeverPrintsMetadataValues() {
        HealingContext ctx = HealingContext.of(null, null, By.id("a"), "selectDropdownByText", 0L,
                Map.of(ColdIntent.OPTION_TEXT, "jane.doe@example.org", ColdIntent.BDD_STEP, "I pay with 4111 1111 1111 1111"));
        String s = ctx.toString();
        Assert.assertFalse(s.contains("jane.doe") || s.contains("4111"), s);
        Assert.assertTrue(s.contains(ColdIntent.OPTION_TEXT) && s.contains(ColdIntent.BDD_STEP), "keys stay visible for debugging: " + s);
    }

    // ───────────── BDD step words and the cold query (measured: step words in a named locator's query lost utility) ─────────────

    @Test
    public void withoutAStepTheQueryIsExactlyTheLocatorQuery() {
        for (By b : new By[]{By.id("shopping-bag"), By.cssSelector("[data-label-default='Shopping bag']"), By.xpath("//a[text()='Sign in']")}) {
            String bare = ColdIntent.parse(b, "clickOnElement", Map.of()).queryText();
            Assert.assertEquals(ColdIntent.parse(b, "clickOnElement", Map.of(ColdIntent.FIELD, "cartIcon", ColdIntent.CALLER, "openCart")).queryText(), bare,
                    "code names never join a locator that names its target");
            Assert.assertEquals(ColdIntent.parse(b, "clickOnElement", Map.of(ColdIntent.BDD_STEP, "When the user opens the shopping cart header")).queryText(), bare,
                    "nor do step words");
        }
    }

    @Test
    public void quotedValuesEmailsAndNumbersNeverBecomeStepWords() {
        String step = "When user clicks \"Jane Doe\" and enters jane.doe@example.org with 4111 1111 1111 1111 into the <card> billing form";
        ColdIntent i = ColdIntent.parse(By.cssSelector("div > :nth-child(2)"), "clickOnElement", Map.of(ColdIntent.BDD_STEP, step));
        List<String> w = i.stepWords();
        for (String leak : List.of("jane", "doe", "example", "4111", "card")) Assert.assertFalse(w.contains(leak), leak + " leaked into: " + w);
        Assert.assertTrue(w.containsAll(List.of("billing", "form")), w.toString());
        Assert.assertTrue(i.queryText().contains("billing"), "a locator that names nothing still takes the step's content words");
        Assert.assertFalse(i.toString().contains("billing"), "step words are never printed by the intent's toString");
    }

    // ───────────── quoted UI labels: embedding only, opaque locators, non-typing actions ─────────────

    @Test
    public void quotedUiLabelsReachOnlyTheInMemoryEmbeddingOfAnOpaqueClick() {
        Map<String, Object> step = Map.of(ColdIntent.BDD_STEP, "When user clicks \"Shopping bag\" in the header");
        ColdIntent opaque = ColdIntent.parse(By.id("x9a2f"), "clickOnElement", step);
        Assert.assertTrue(opaque.targetWords().isEmpty(), "precondition: the locator names nothing");
        Assert.assertEquals(opaque.quotedStepLabels(), List.of("shopping", "bag"));
        String recorded = opaque.queryText();
        Assert.assertFalse(recorded.contains("shopping") || recorded.contains("bag"), "never in the recorded query: " + recorded);
        Assert.assertTrue(opaque.embeddingText(recorded).endsWith("shopping bag"), opaque.embeddingText(recorded));
        Assert.assertFalse(opaque.toString().contains("shopping"), "never printed");
        Assert.assertEquals(ColdIntent.parse(By.xpath("(//button)[3]"), "hoverOverElement", step).quotedStepLabels(), List.of("shopping", "bag"));
    }

    @Test
    public void quotedValuesStayOutWhereTheyCanBeData() {
        Map<String, Object> step = Map.of(ColdIntent.BDD_STEP, "When user enters \"Jane Doe\" into the name box");
        Assert.assertEquals(ColdIntent.parse(By.id("x9a2f"), "sendData", step).quotedStepLabels(), List.of(), "typing: a quoted value is user data");
        Assert.assertEquals(ColdIntent.parse(By.id("x9a2f"), "findElement", step).quotedStepLabels(), List.of(), "unknown use: no labels");
        Assert.assertEquals(ColdIntent.parse(By.id("cart-icon"), "clickOnElement", Map.of(ColdIntent.BDD_STEP, "When user clicks \"Shopping bag\""))
                .quotedStepLabels(), List.of(), "a locator that names its target keeps its query exactly");
        ColdIntent junk = ColdIntent.parse(By.id("x9a2f"), "clickOnElement", Map.of(ColdIntent.BDD_STEP,
                "When user clicks \"jane.doe@example.org\" or \"Order 4471\" or \"https://x.org/a\" or \"<label>\" or \"one two three four five\" or \"   \""));
        Assert.assertEquals(junk.quotedStepLabels(), List.of(), "e-mails, digits, URLs, placeholders, long or blank quotes never count");
        String bare = ColdIntent.parse(By.id("x9a2f"), "clickOnElement", Map.of()).queryText();
        Assert.assertEquals(ColdIntent.parse(By.id("x9a2f"), "clickOnElement", Map.of()).embeddingText(bare), bare, "no step: byte-identical");
    }
}

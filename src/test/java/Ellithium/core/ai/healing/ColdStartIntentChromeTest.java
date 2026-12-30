package Ellithium.core.ai.healing;

import Ellithium.Utilities.interactions.ElementActions;
import Ellithium.Utilities.interactions.SelectActions;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** Cold start (no baseline) on a real DOM: live control state, the state-query contract and pre-ranking action filters. */
public class ColdStartIntentChromeTest {
    private ChromeDriver driver;

    private static final String PAGE = "<main><h2>Account</h2>"
            + "<label><input id='remember-me' type='checkbox' checked> Remember me</label>"
            + "<input id='email-display' readonly placeholder='Email on file'>"
            + "<input id='contact-email' type='email' placeholder='Your email'>"
            + "<select id='bill-state'><option>Cairo</option><option>Giza</option></select>"
            + "<select id='ship-country'><option>Egypt</option><option>Canada</option></select>"
            + "<button id='save' disabled>Save</button><div id='save-wrap'><button id='inner-save'>Go</button></div>"
            + "<span id='plain'>Just text</span></main>";

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1280,900");
        driver = new ChromeDriver(o);
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode("<html><body>" + PAGE + "</body></html>", StandardCharsets.UTF_8).replace("+", "%20"));
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> struct(String id) {
        for (Map<String, Object> m : CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200)) {
            if (id.equals(m.get("id"))) return (Map<String, Object>) m.get("struct");
        }
        throw new AssertionError("not harvested: " + id);
    }

    @Test
    public void harvestCarriesLiveControlState() {
        Assert.assertNotNull(struct("email-display").get("ro"), "read-only");
        Assert.assertNull(struct("contact-email").get("ro"));
        Assert.assertNotNull(struct("save").get("dis"), "disabled");
        Assert.assertEquals(struct("ship-country").get("opts"), "Egypt\nCanada");
    }

    @Test
    public void baselinesNeverStoreLiveControlState() {
        WebElement sel = driver.findElement(By.id("ship-country"));
        ElementFingerprint fp = ElementFingerprint.capture(driver, By.cssSelector("x-never"), sel);
        Map<String, Object> s = StructuralTerms.baselineStruct(fp);
        Assert.assertNotNull(s);
        for (String k : new String[]{"ro", "dis", "opts", "optv"}) Assert.assertFalse(s.containsKey(k), k + " stored in a baseline");
    }

    @Test
    public void enabledStateResolvesToAControl() {
        Assert.assertNull(HealingOrchestrator.resolveEnablableControl(driver.findElement(By.id("plain")), "T", driver));
        Assert.assertEquals(HealingOrchestrator.resolveEnablableControl(driver.findElement(By.id("save-wrap")), "T", driver).getAttribute("id"), "inner-save");
        Assert.assertEquals(HealingOrchestrator.resolveEnablableControl(driver.findElement(By.id("save")), "T", driver).getAttribute("id"), "save");
    }

    /** Healing attempts recorded for a broken locator (every tier attempt writes one telemetry record). */
    private static int healRecords(By broken) {
        int n = 0;
        for (HealingTelemetryStore.TelemetryRecord r : HealingTelemetryStore.getAllRecords()) if (broken.toString().equals(r.brokenLocator)) n++;
        return n;
    }

    /** Persisted telemetry queries for a broken locator. */
    private static List<String> recordedQueries(By broken) {
        List<String> q = new java.util.ArrayList<>();
        for (HealingTelemetryStore.TelemetryRecord r : HealingTelemetryStore.getAllRecords()) {
            if (broken.toString().equals(r.brokenLocator) && r.query != null) q.add(r.query.toLowerCase(java.util.Locale.ROOT));
        }
        return q;
    }

    @Test
    public void stateQueriesNeverStartAHealButReuseAValidatedOne() {
        ElementActions<WebDriver> actions = new ElementActions<>(driver);
        driver.executeScript("var l=document.createElement('label');l.id='optin-row';"
                + "l.innerHTML=\"<input id='newsletterOptIn' type='checkbox' checked> Newsletter\";document.querySelector('main').appendChild(l);");
        try {
            By optIn = By.id("newsletterOptIn");
            WebElement real = actions.findWebElement(optIn, "clickOnElement");          // works: its baseline is captured
            driver.executeScript("arguments[0].id='newsletter-opt-in';", real);           // the app renames it

            int before = healRecords(optIn);
            Assert.assertFalse(actions.isElementDisplayed(optIn, 1, 100), "a missing element is not displayed");
            Assert.assertFalse(actions.isElementSelected(optIn, 1, 100), "no validated heal yet: the state query does not start one");
            Assert.assertFalse(actions.isElementEnabled(optIn, 1, 100));
            Assert.assertEquals(healRecords(optIn), before, "no state query made a single healing attempt");

            WebElement healed = actions.findWebElement(optIn, "clickOnElement");
            Assert.assertEquals(healed, real, "the action heals onto the very same element");
            int afterHeal = healRecords(optIn);
            Assert.assertTrue(afterHeal > before, "the action did heal");

            Assert.assertTrue(actions.isElementSelected(optIn, 1, 100), "the validated heal is reused");
            driver.executeScript("arguments[0].checked=false;", real);
            Assert.assertFalse(actions.isElementSelected(optIn, 1, 100), "the live state of the native control is read, not a cached answer");
            Assert.assertTrue(actions.isElementEnabled(optIn, 1, 100));
            driver.executeScript("arguments[0].disabled=true;", real);
            Assert.assertFalse(actions.isElementEnabled(optIn, 1, 100), "the enabled state is live too");
            Assert.assertFalse(actions.isElementDisplayed(optIn, 1, 100), "isElementDisplayed neither heals nor reuses a heal");
            Assert.assertEquals(healRecords(optIn), afterHeal, "reusing the heal never heals again");
        } finally {
            driver.executeScript("var r=document.getElementById('optin-row'); if (r) r.remove();");
        }
    }

    @Test
    public void selectByTextHealsToTheDropdownOfferingTheOption() {
        new SelectActions<>(driver).selectDropdownByText(By.id("country"), "Canada", 3, 200);
        Assert.assertEquals(driver.findElement(By.id("ship-country")).getAttribute("value"), "Canada");
        Assert.assertEquals(driver.findElement(By.id("bill-state")).getAttribute("value"), "Cairo", "the other dropdown is untouched");
        List<String> queries = recordedQueries(By.id("country"));
        Assert.assertFalse(queries.isEmpty(), "the heal recorded its query");
        for (String q : queries) Assert.assertFalse(q.contains("canada"), "the option text (runtime data) is never persisted: " + q);
    }

    @Test
    public void typingSkipsTheReadOnlyLookAlike() {
        new ElementActions<>(driver).sendData(By.id("email"), "jane@example.org", 3, 200);
        Assert.assertEquals(driver.findElement(By.id("contact-email")).getAttribute("value"), "jane@example.org");
        Assert.assertEquals(driver.findElement(By.id("email-display")).getAttribute("value"), "", "read-only field untouched");
        for (String q : recordedQueries(By.id("email"))) Assert.assertFalse(q.contains("jane"), "the typed value is never persisted: " + q);
    }
    /** The struct signature of one element, through the same per-element fetch the healer uses for Tier-1 hits. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchedStruct(String id) {
        List<Map<String, Object>> a = CandidateAttributeBatcher.fetch(driver, List.of(driver.findElement(By.id(id))));
        Assert.assertNotNull(a);
        return (Map<String, Object>) a.get(0).get("struct");
    }

    private void inject(String id, String html) {
        driver.executeScript("var d=document.createElement('div');d.id=arguments[0];d.innerHTML=arguments[1];document.querySelector('main').appendChild(d);", id, html);
    }

    private void remove(String id) {
        driver.executeScript("var d=document.getElementById(arguments[0]); if (d) d.remove();", id);
    }

    private static int successes(By broken) {
        int n = 0;
        for (HealingTelemetryStore.TelemetryRecord r : HealingTelemetryStore.getAllRecords()) if (broken.toString().equals(r.brokenLocator) && r.success) n++;
        return n;
    }

    @Test
    public void deletedBillingFieldNeverSendsTextIntoShipping() {
        inject("checkout-form", "<form><label for='shipping-address'>Shipping address</label><input id='shipping-address' name='shipping-address'>"
                + "<label for='contact-mail'>E-mail</label><input id='contact-mail' type='email'></form>");
        try {
            By billing = By.id("billing-address");
            Assert.expectThrows(org.openqa.selenium.NoSuchElementException.class,
                    () -> new ElementActions<>(driver).sendData(billing, "12 Nile St", 2, 200));
            Assert.assertEquals(driver.findElement(By.id("shipping-address")).getAttribute("value"), "", "the sibling is untouched");
            Assert.assertEquals(driver.findElement(By.id("contact-mail")).getAttribute("value"), "");
            Assert.assertEquals(successes(billing), 0, "no tier reported a used heal");
            Assert.assertNull(AISelfHealer.getCachedHealedLocator(driver, billing), "nothing cached for reuse");
        } finally {
            remove("checkout-form");
        }
    }

    @Test
    public void harvestBoundsOptionListsAndInnerSelectCounts() {
        StringBuilder many = new StringBuilder("<select id='many'>");
        for (int k = 0; k < 81; k++) many.append("<option>").append(k == 0 ? "x".repeat(81) : "opt" + k).append("</option>");
        many.append("</select><div id='twelve'>");
        for (int k = 0; k < 12; k++) many.append("<select><option>a</option></select>");
        many.append("</div><div id='one-select'><select><option>Egypt</option></select></div>");
        inject("bounds", many.toString());
        try {
            Map<String, Object> st = fetchedStruct("many");
            String[] opts = ((String) st.get("opts")).split("\n");
            Assert.assertEquals(opts.length, 80, "at most 80 options are read");
            Assert.assertEquals(opts[0].length(), 80, "each option text is cut to 80 characters");
            Assert.assertEquals(((String) st.get("optv")).split("\n").length, 80);
            Assert.assertEquals(((Number) fetchedStruct("twelve").get("isel")).intValue(), 9, "inner select count is capped");
            Assert.assertNull(fetchedStruct("twelve").get("opts"), "no options for an ambiguous wrapper");
            Assert.assertEquals(((Number) fetchedStruct("one-select").get("isel")).intValue(), 1);
            Assert.assertEquals(fetchedStruct("one-select").get("opts"), "Egypt", "a single inner select lends its options to the wrapper");
        } finally {
            remove("bounds");
        }
    }

    @Test
    public void pollingAStateQueryNeverHealsOntoABackgroundLookAlike() throws Exception {
        inject("polling", "<div role='dialog' aria-label='Background'><button>Place order</button></div>");
        driver.executeScript("setTimeout(function(){var b=document.createElement('button');b.id='place-order-btn';b.textContent='Place order';"
                + "document.getElementById('polling').appendChild(b);}, 1500);");
        try {
            By submit = By.id("submitOrder");
            ElementActions<WebDriver> actions = new ElementActions<>(driver);
            int before = HealingTelemetryStore.getAllRecords().size();
            long end = System.currentTimeMillis() + 3_000;
            int polls = 0;
            while (System.currentTimeMillis() < end) {
                Assert.assertFalse(actions.isElementEnabled(submit, 0, 50), "poll " + polls + " must not report a look-alike as the target");
                polls++;
                Thread.sleep(250);
            }
            Assert.assertTrue(polls >= 5, "the predicate was polled before and after the real button rendered");
            Assert.assertEquals(driver.findElements(By.id("place-order-btn")).size(), 1, "the real (renamed) button did render");
            long mine = HealingTelemetryStore.getAllRecords().stream().skip(before).filter(r -> submit.toString().equals(r.brokenLocator)).count();
            Assert.assertEquals(mine, 0L, "polling made no healing attempt at all");
        } finally {
            remove("polling");
        }
    }
    // ───────────── hostile-review regressions (live DOM) ─────────────

    @Test
    public void ancestorDisabledAndInheritedEditableStateIsHarvested() {
        inject("live-state", "<fieldset disabled><input id='fs-in'></fieldset><input id='free-in'>"
                + "<div id='ed' contenteditable='true'><p id='ed-child'>x</p></div>");
        try {
            Assert.assertNotNull(fetchedStruct("fs-in").get("dis"), "an input in a disabled fieldset is disabled");
            Assert.assertNull(fetchedStruct("free-in").get("dis"));
            Assert.assertNotNull(fetchedStruct("ed-child").get("ce"), "a child of an editor is editable");
            Assert.assertNull(fetchedStruct("ed").get("ce"), "the editor root carries its own attribute");
            ColdIntent typing = ColdIntent.of(By.id("fs-in-renamed"), "sendData");
            Map<String, Object> a = CandidateAttributeBatcher.fetch(driver, List.of(driver.findElement(By.id("fs-in")))).get(0);
            Assert.assertTrue(typing.typingBlocked(a), "typing into a fieldset-disabled field abstains");
            ElementFingerprint fp = ElementFingerprint.capture(driver, By.id("ed-child"), driver.findElement(By.id("ed-child")));
            Assert.assertNotNull(fp);
            String stored = new com.google.gson.Gson().toJson(fp);
            Assert.assertTrue(stored.contains("\"struct\""), "the baseline keeps its structural signature");
            Assert.assertFalse(stored.contains("\"ce\"") || stored.contains("\"dis\""), "live state never enters a baseline: " + stored);
        } finally {
            remove("live-state");
        }
    }

    @Test
    public void svgCandidatesHarvestWithoutScriptErrors() {
        inject("svg-box", "<button id='svg-btn'><svg id='svg-icon' class='icon search' viewBox='0 0 4 4'><path class='p' d='M0 0h4v4z'/></svg></button>");
        try {
            List<Map<String, Object>> a = CandidateAttributeBatcher.fetch(driver, List.of(driver.findElement(By.id("svg-icon"))));
            Assert.assertNotNull(a, "SVGAnimatedString className never breaks the batch script");
            Assert.assertEquals(String.valueOf(a.get(0).get("tag")), "svg");
            Assert.assertNotNull(CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200));
        } finally {
            remove("svg-box");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void enabledStateResolvesOnlyAnUnambiguousControl() throws Exception {
        inject("ctl", "<div id='two'><button id='c1'>Cancel</button><button id='c2' disabled>Save</button></div>"
                + "<div id='one'><button id='only' disabled>Pay</button></div><a id='lnk' href='#x'>Next</a><div id='none'>text</div>"
                + "<label id='lab'><input id='lab-in' type='checkbox' disabled> Agree</label>");
        try {
            java.lang.reflect.Field f = ElementActions.class.getDeclaredField("ENABLABLE_JS");
            f.setAccessible(true);
            String actionsJs = (String) f.get(null);
            String[][] cases = {{"two", null}, {"one", "only"}, {"lnk", "lnk"}, {"none", null}, {"lab", "lab-in"}, {"c2", "c2"}};
            for (String[] c : cases) {
                WebElement el = driver.findElement(By.id(c[0]));
                WebElement healer = HealingOrchestrator.resolveEnablableControl(el, "T", driver);
                Object actions = driver.executeScript(actionsJs, el);
                Assert.assertEquals(healer == null ? null : healer.getAttribute("id"), c[1], "healer resolution of " + c[0]);
                Assert.assertEquals(actions instanceof WebElement w ? w.getAttribute("id") : null, c[1], "action-layer resolution of " + c[0]);
            }
        } finally {
            remove("ctl");
        }
    }

    @Test
    public void selectionStateResolvesTheSameControlInBothLayers() throws Exception {
        inject("sel", "<label id='s-lab'><input id='s-cb' type='checkbox'> A</label><div id='s-two'><input type='radio' name='r'><input type='radio' name='r'></div>"
                + "<div id='s-one'><input id='s-only' type='radio'></div><div id='s-aria' role='checkbox' aria-checked='true'>B</div>"
                + "<select id='s-sel'><option id='s-opt'>x</option></select>");
        try {
            java.lang.reflect.Field f = ElementActions.class.getDeclaredField("NATIVE_SELECTABLE_JS");
            f.setAccessible(true);
            String actionsJs = (String) f.get(null);
            String[][] cases = {{"s-lab", "s-cb"}, {"s-two", null}, {"s-one", "s-only"}, {"s-aria", null}, {"s-opt", "s-opt"}, {"s-cb", "s-cb"}};
            for (String[] c : cases) {
                WebElement el = driver.findElement(By.id(c[0]));
                WebElement healer = HealingOrchestrator.resolveSelectableControl(el, "T", driver);
                Object actions = driver.executeScript(actionsJs, el);
                Assert.assertEquals(healer == null ? null : healer.getAttribute("id"), c[1], "healer resolution of " + c[0]);
                Assert.assertEquals(actions instanceof WebElement w ? w.getAttribute("id") : null, c[1], "action-layer resolution of " + c[0]);
            }
        } finally {
            remove("sel");
        }
    }

    @Test
    public void resolverFallbackAppliesTheColdSafeguards() {
        inject("fallback", "<input id='shipping-address'><input id='contact-mail' type='email'><button id='go-btn'>Go</button>");
        try {
            WebElement shipping = driver.findElement(By.id("shipping-address"));
            Assert.assertFalse(bound(By.id("billing-address"), "sendData", () -> SemanticLocatorResolver.coldSafeguardsPass(driver, shipping)),
                    "a sibling of the missing target");
            Assert.assertFalse(bound(By.cssSelector("div > :nth-child(3)"), "clickOnElement",
                    () -> SemanticLocatorResolver.coldSafeguardsPass(driver, driver.findElement(By.id("go-btn")))), "an opaque locator");
            Assert.assertFalse(bound(By.id("mail"), "sendData",
                    () -> SemanticLocatorResolver.coldSafeguardsPass(driver, driver.findElement(By.id("go-btn")))), "typing into a button");
            Assert.assertTrue(bound(By.id("mail-input"), "sendData",
                    () -> SemanticLocatorResolver.coldSafeguardsPass(driver, driver.findElement(By.id("contact-mail")))),
                    "a renamed field of the same identity passes");
        } finally {
            remove("fallback");
        }
    }

    private static <T> T bound(By broken, String action, java.util.function.Supplier<T> body) {
        Ellithium.core.ai.context.HealingContext ctx = Ellithium.core.ai.context.HealingContext.of(null, null, broken, action, 10_000L, Map.of());
        return Ellithium.core.ai.context.HealingContext.getWith(ctx, body::get);
    }

    @Test
    public void reusingAHealForAStateQueryNeverWaitsForTheImplicitTimeout() {
        inject("wait", "<button id='checkout-now'>Checkout now</button>");
        java.time.Duration implicit = java.time.Duration.ofSeconds(3);
        try {
            By broken = By.id("checkoutNow");
            // a validated heal: replay requires a baseline under the broken locator (cold heals below the store guard are never replayed)
            BaselineStore.capture(driver, broken, driver.findElement(By.id("checkout-now")));
            AISelfHealer.cacheHealedLocator(driver, broken, By.id("checkout-now"), 0.95, "checkout");
            Assert.assertNotNull(AISelfHealer.getCachedHealedLocator(driver, broken), "precondition: a validated heal is cached");
            driver.manage().timeouts().implicitlyWait(implicit);
            long t0 = System.nanoTime();
            boolean enabled = new ElementActions<>(driver).isElementEnabled(broken, 0, 50);
            double secs = (System.nanoTime() - t0) / 1e9;
            Assert.assertTrue(enabled, "the reused heal answers");
            Assert.assertEquals(driver.manage().timeouts().getImplicitWaitTimeout(), implicit, "the test's implicit wait is restored");
            Assert.assertTrue(secs < 2 * implicit.getSeconds() - 0.5, "at most the query's own wait, never a second implicit timeout: " + secs);
        } finally {
            driver.manage().timeouts().implicitlyWait(java.time.Duration.ZERO);
            remove("wait");
        }
    }
    @Test
    public void aWordPoolHitNoLongerHidesThePageScanCandidates() {
        inject("union", "<p class='signup-note'>Signup closes soon</p><form><button id='register-now' type='button'>Register</button></form>");
        try {
            Map<WebElement, Double> scan = EnsembleHealer.coldScanCandidates(driver, "clickOnElement", null, "signup-button");
            Assert.assertTrue(scan.containsKey(driver.findElement(By.id("register-now"))), "the page scan offers the button the words never name");
            Assert.assertTrue(scan.size() <= 150, "bounded scan");
            Ellithium.core.ai.models.HealingHints hints = new Ellithium.core.ai.models.HealingHints();
            hints.add(driver.findElement(By.cssSelector(".signup-note")), By.cssSelector(".signup-note"), 0.9, "word match", 1);
            EnsembleHealer.tryEnsembleHeal(driver, By.id("signup-button"), "clickOnElement", "testSignup", "by", "signup-button", null, hints);
            Assert.assertTrue(hints.getTier2PoolSize() > 1, "the cold ranking scored the word hit AND the scan candidates: " + hints.getTier2PoolSize());
        } finally {
            remove("union");
        }
    }

    @Test
    public void anAttributeReadStaysOnTheHealedElement() {
        inject("attr", "<label id='agree-lab'><input id='agree-box' type='checkbox' value='yes'> I agree</label>");
        try {
            WebElement box = driver.findElement(By.id("agree-box"));
            Assert.assertEquals(HealingOrchestrator.resolveInteractiveElement(box, "getAttributeValue", null, "T", driver).getAttribute("id"), "agree-box",
                    "an attribute read is never moved to the label");
            Assert.assertEquals(HealingOrchestrator.resolveInteractiveElement(box, "getElementText", null, "T", driver).getAttribute("id"), "agree-lab",
                    "a text read still moves to the element that carries the text");
        } finally {
            remove("attr");
        }
    }

    @Test
    public void aColdHealNeverProbesTheSameRejectedMutationTwice() {
        inject("probes", "<button class='save-btn'>Save</button><button class='save-btn'>Save</button><a id='saveLink' href='#s'>Save</a>");
        try {
            java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
            org.openqa.selenium.support.events.WebDriverListener counter = new org.openqa.selenium.support.events.WebDriverListener() {
                // every element lookup and every batched probe script (its argument is the list of probes) counts as probes
                @Override public void beforeAnyWebDriverCall(WebDriver d, java.lang.reflect.Method m, Object[] args) {
                    if (m.getName().startsWith("findElement")) probes.incrementAndGet();
                    else if ("executeScript".equals(m.getName()) && args != null && args.length > 1 && args[1] instanceof Object[] a
                            && a.length == 1 && a[0] instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof List<?>) probes.addAndGet(l.size());
                }
            };
            WebDriver counted = new org.openqa.selenium.support.events.EventFiringDecorator<>(counter).decorate(driver);
            By broken = By.id("save-btn");
            Ellithium.core.ai.context.HealingContext ctx = Ellithium.core.ai.context.HealingContext.of(null, null, broken, "clickOnElement", 10_000L, Map.of());
            int[] perPass = new int[2];
            Ellithium.core.ai.context.HealingContext.getWith(ctx, () -> {
                for (int pass = 0; pass < 2; pass++) {
                    int before = probes.get();
                    Ellithium.core.ai.scoring.LocatorMutationEngine.findMutationHit(broken, counted, null, null, true);
                    perPass[pass] = probes.get() - before;
                }
                return null;
            });
            Assert.assertTrue(perPass[0] > 0, "the first tier probed mutations: " + perPass[0]);
            Assert.assertEquals(perPass[1], 0, "a later tier in the same heal probes nothing it already settled (first pass: " + perPass[0] + ")");
        } finally {
            remove("probes");
        }
    }

    @Test
    public void typedValuesOptionTextAndStepDataNeverReachADiskFile() throws Exception {
        // markers unique to this run: a report merges earlier runs' entries, which must never count here
        String run = Long.toString(System.nanoTime(), 36).replaceAll("[0-9]", "q");
        String typed = "jane.private+" + run + "@example.org", option = "Zxqv Private Option", quoted = "Qwzx Secretname " + run;
        inject("pii", "<label for='contact-mail2'>E-mail</label><input id='contact-mail2' type='email'>"
                + "<select id='pick-zone'><option>Other</option><option>" + option + "</option></select><button id='pay-now-btn'>Pay now</button>");
        long start = System.currentTimeMillis() - 1000;
        try {
            Ellithium.core.ai.reporting.BddStepContext.set("When user pays as \"" + quoted + "\" with 4111 1111 1111 1111 from jane.step+" + run + "@example.org");
            ElementActions<ChromeDriver> actions = new ElementActions<>(driver);
            try { actions.sendData(By.id("contact-mail"), typed, 3, 200); } catch (RuntimeException ignored) { }
            try { new SelectActions<>(driver).selectDropdownByText(By.id("zone"), option, 3, 200); } catch (RuntimeException ignored) { }
            try { actions.clickOnElement(By.id("x9a2f"), 2, 200); } catch (RuntimeException ignored) { }
            // a later passing lookup of the typed field (the moment a warm baseline is captured)
            try { actions.findWebElement(By.id("contact-mail2")); } catch (RuntimeException ignored) { }
        } finally {
            Ellithium.core.ai.reporting.BddStepContext.clear();
            Ellithium.core.ai.HealingTelemetryStore.flush();
            BaselineStore.flush();
            try { Ellithium.core.ai.reporting.AIHealingReporter.generateReport(); } catch (RuntimeException ignored) { }
            remove("pii");
        }
        List<String> leaks = new java.util.ArrayList<>();
        java.nio.file.Path root = java.nio.file.Paths.get("").toAbsolutePath();
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(root.resolve("Test-Output"))) {
            for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) files::iterator) {
                if (!java.nio.file.Files.isRegularFile(f) || java.nio.file.Files.getLastModifiedTime(f).toMillis() < start || java.nio.file.Files.size(f) > 50_000_000) continue;
                String body = new String(java.nio.file.Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
                // intent data only: the option text is also page content (the select shows it), which baselines describe by design
                for (String marker : List.of(typed, quoted, "jane.step+" + run)) if (body.contains(marker)) leaks.add(root.relativize(f) + " <- " + marker);
            }
        }
        Assert.assertTrue(leaks.isEmpty(), "no typed value or step data in any file written by the run: " + leaks);
    }
}

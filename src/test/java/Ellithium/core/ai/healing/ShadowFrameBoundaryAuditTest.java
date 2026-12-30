package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.Utilities.interactions.ElementActions;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.scoring.ElementVectorCache;
import com.sun.net.httpserver.HttpServer;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * AUDIT (documents current behaviour, does not gate the build on known gaps): baseline capture and
 * Tier 1/2 healing across modern DOM boundaries — open / nested / closed shadow roots, same-origin
 * iframes (1 and 2 levels), shadow-in-iframe, and an SPA re-render (stale reference + new attributes).
 *
 * <p>Path per case (Tier 3 disabled, zero LLM calls): V1 page -> {@link ElementActions#findWebElement}
 * (the production find path, which captures the baseline, incl. the ShadowDomResolver fallback) ->
 * V2 page with the target's id/class changed -> the same {@link HealingRequest} BaseActions builds ->
 * {@link HealingOrchestrator#heal}. The returned element is then used from the caller's context
 * (as a test would), and the reconstructed locator is re-tried from the caller's context.</p>
 *
 * <p>Only behaviour that works is asserted; every row is printed in a table for the audit report.</p>
 */
public class ShadowFrameBoundaryAuditTest {

    private WebDriver driver;
    private HttpServer server;
    private String base;
    private final Map<String, String> routes = new ConcurrentHashMap<>();
    private final List<String[]> rows = new ArrayList<>();
    private final Map<String, String> verdicts = new LinkedHashMap<>();

    private HealingStrategy origStrategy;
    private boolean origT1, origT2, origT3;

    @BeforeClass
    public void setup() throws Exception {
        AIConfigLoader.initialize();
        origStrategy = AIConfigLoader.getHealingStrategy();
        origT1 = AIConfigLoader.isTier1Enabled();
        origT2 = AIConfigLoader.isTier2Enabled();
        origT3 = AIConfigLoader.isTier3Enabled();
        setStrategy(HealingStrategy.HEAL_AND_CONTINUE);
        AIConfigLoader.setTier1Enabled(true);
        AIConfigLoader.setTier2Enabled(true);
        AIConfigLoader.setTier3Enabled(false);
        EnsembleHealer.initializeAsync();
        EnsembleHealer.awaitInit();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = routes.getOrDefault(ex.getRequestURI().getPath(), "<html><body>404</body></html>");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1280,900");
        driver = new ChromeDriver(o);
    }

    @AfterClass(alwaysRun = true)
    public void teardown() {
        StringBuilder sb = new StringBuilder("\n=== SHADOW / IFRAME / SPA HEALING AUDIT ===\n");
        sb.append(String.format("%-26s | %-40s | %-7s | %-48s | %s%n", "case", "baseline (empty fields)", "in pool", "heal", "use / reuse"));
        for (String[] r : rows) sb.append(String.format("%-26s | %-40s | %-7s | %-48s | %s%n", (Object[]) r));
        System.out.println(sb);
        try { if (driver != null) driver.quit(); } catch (Exception ignored) {}
        try { if (server != null) server.stop(0); } catch (Exception ignored) {}
        try {
            setStrategy(origStrategy);
            AIConfigLoader.setTier1Enabled(origT1);
            AIConfigLoader.setTier2Enabled(origT2);
            AIConfigLoader.setTier3Enabled(origT3);
        } catch (Exception ignored) {}
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        ElementVectorCache.getInstance().clearDocCache();
    }

    private static void setStrategy(HealingStrategy s) throws Exception {
        Field f = AIConfigLoader.class.getDeclaredField("healingStrategy");
        f.setAccessible(true);
        f.set(null, s);
    }

    // ───────────────────────── fixtures ─────────────────────────

    private static String panel(String id, String cls, String text) {
        return "<div class='panel'><h2>Order summary</h2><p>Review the items before you pay.</p>"
                + "<button id='cancel-btn' class='btn btn-secondary' type='button'>Cancel</button>"
                + "<button id='save-draft' class='btn btn-secondary' type='button'>Save draft</button>"
                + "<button id='" + id + "' class='" + cls + "' type='button'>" + text + "</button></div>";
    }

    private static final String V1_ID = "submit-order", V1_CLS = "btn btn-primary", V1_TXT = "Submit order";
    private static final String V2_ID = "checkout-cta-7f3", V2_CLS = "button button--main", V2_TXT_SAME = "Submit order";

    private static String page(String inner) {
        return "<html><head><title>Shop</title></head><body><header><nav><a id='home' href='/'>Home</a>"
                + "<a id='help' href='/help'>Help</a></nav></header><main><h1>Checkout</h1>" + inner
                + "</main><footer><a id='terms' href='/terms'>Terms</a></footer></body></html>";
    }

    private static String js(String s) { return s.replace("\\", "\\\\").replace("'", "\\'"); }

    private static String shadowHost(String hostTag, String mode, String innerHtml) {
        return "<" + hostTag + " id='host'></" + hostTag + "><script>(function(){var r=document.getElementById('host')"
                + ".attachShadow({mode:'" + mode + "'});r.innerHTML='" + js(innerHtml) + "';})();</script>";
    }

    private static String nestedShadow(String innerHtml) {
        String outerInner = "<section class='wrap'><inner-card id='inner'></inner-card></section>";
        return "<outer-shell id='host'></outer-shell><script>(function(){var r=document.getElementById('host')"
                + ".attachShadow({mode:'open'});r.innerHTML='" + js(outerInner) + "';"
                + "var r2=r.getElementById('inner').attachShadow({mode:'open'});r2.innerHTML='" + js(innerHtml) + "';})();</script>";
    }

    // ───────────────────────── harness ─────────────────────────

    private record Ctx(Consumer<WebDriver> enter) {}

    private static final Ctx TOP = new Ctx(d -> d.switchTo().defaultContent());

    private static Ctx frames(String... ids) {
        return new Ctx(d -> {
            d.switchTo().defaultContent();
            for (String id : ids) d.switchTo().frame(id);
        });
    }

    private String ctxName() {
        try {
            Object o = ((JavascriptExecutor) driver).executeScript(
                    "var n=[],w=window;try{while(w!==w.top){n.unshift(w.frameElement?(w.frameElement.id||'?'):'?');w=w.parent;}}catch(e){n.unshift('x');}return n.length?n.join('>'):'top';");
            return String.valueOf(o);
        } catch (Exception e) {
            return "err:" + e.getClass().getSimpleName();
        }
    }

    private static String empties(ElementFingerprint fp) {
        if (fp == null) return "NONE";
        List<String> e = new ArrayList<>();
        if (fp.getText() == null) e.add("text");
        if (fp.getIdXPath() == null) e.add("idXPath");
        if (fp.getLandmark() == null) e.add("landmark");
        if (fp.getNearestHeading() == null) e.add("heading");
        if (fp.getNeighborText() == null) e.add("neighbor");
        if (fp.getParentTag() == null) e.add("parentTag");
        if (fp.getDupCount() < 1) e.add("dup");
        String fr = fp.getIframeChain().isEmpty() ? "" : " ifc=" + fp.getIframeChain();
        return "yes" + (e.isEmpty() ? "" : " -" + String.join(",", e)) + fr;
    }

    private boolean targetInPool(Ctx where, String targetId) {
        where.enter().accept(driver);
        List<Map<String, Object>> pool = CandidateAttributeBatcher.harvestCandidates(driver, "CLICK", 1200);
        CandidateAttributeBatcher.clearPool(driver);
        driver.switchTo().defaultContent();
        return pool.stream().anyMatch(m -> targetId.equals(m.get("id")));
    }

    private String idOf(WebElement el) {
        return String.valueOf(((JavascriptExecutor) driver).executeScript("return arguments[0].id;", el));
    }

    /**
     * Runs one case and returns a verdict: CORRECT / WRONG(id) / ABSTAIN / EXCEPTION(...).
     * {@code poolCtx} is the context where the target actually lives (to measure pool presence
     * independently of the healer's own context handling).
     */
    private String runCase(String name, String path, String v1Html, String v2Html,
                           Map<String, String> v1Extra, Map<String, String> v2Extra,
                           Ctx userCtx, Ctx poolCtx, By locator, String expectedId) {
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        String[] row = {name, "", "", "", ""};
        String verdict;
        try {
            routes.put(path, v1Html);
            routes.putAll(v1Extra);
            driver.get(base + path);
            userCtx.enter().accept(driver);
            ElementActions<WebDriver> actions = new ElementActions<>(driver);
            ElementFingerprint fp = null;
            try {
                actions.findWebElement(locator, "clickOnElement");
                fp = BaselineStore.getBaseline(driver, locator);
            } catch (Exception e) {
                row[1] = "find FAILED: " + e.getClass().getSimpleName();
            }
            if (row[1].isEmpty()) row[1] = empties(fp);

            routes.put(path, v2Html);
            routes.putAll(v2Extra);
            driver.switchTo().defaultContent();
            driver.get(base + path);
            row[2] = targetInPool(poolCtx, expectedId) ? "yes" : "NO";

            userCtx.enter().accept(driver);
            String before = ctxName();
            HealOutcome out;
            try {
                out = heal(locator, fp);
            } catch (Exception e) {
                row[3] = "EXCEPTION " + e.getClass().getSimpleName();
                verdicts.put(name, "EXCEPTION");
                rows.add(row);
                return "EXCEPTION";
            }
            String after = ctxName();
            if (out == null || out.element() == null) {
                verdict = "ABSTAIN";
                row[3] = "ABSTAIN";
            } else {
                String got;
                try {
                    got = idOf(out.element());
                } catch (Exception e) {
                    // element belongs to another browsing context than the one the driver is left in
                    userCtx.enter().accept(driver);
                    try { got = idOf(out.element()) + "(only after re-entering ctx)"; }
                    catch (Exception e2) { got = "unreadable:" + e.getClass().getSimpleName(); }
                }
                verdict = got.startsWith(expectedId) ? "CORRECT" : "WRONG(" + got + ")";
                row[3] = verdict + " t" + out.tier() + String.format(" s=%.2f", out.score());
                String loc = String.valueOf(out.reconstructedLocator()).replace("By.", "");
                // reuse: does the reconstructed locator work from the caller's context (cache reuse path)?
                String reuse = "n/a";
                if (out.reconstructedLocator() != null) {
                    userCtx.enter().accept(driver);
                    try { reuse = driver.findElements(out.reconstructedLocator()).size() + " hits"; }
                    catch (Exception e) { reuse = "err " + e.getClass().getSimpleName(); }
                }
                row[4] = "ctx " + before + "->" + after + "; loc=" + loc + " reuse=" + reuse;
            }
            if (row[4].isEmpty()) row[4] = "ctx " + before + "->" + after;
        } catch (Exception e) {
            verdict = "EXCEPTION " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0];
            row[3] = verdict;
        } finally {
            try { driver.switchTo().defaultContent(); } catch (Exception ignored) {}
        }
        rows.add(row);
        verdicts.put(name, verdict);
        return verdict;
    }

    /** Same request BaseActions.buildHealingRequest builds for an explicit "clickOnElement" find. */
    private HealOutcome heal(By locator, ElementFingerprint fp) {
        String val = locator.toString().replaceFirst("^By\\.[\\w.]+:\\s*", "");
        ElementFingerprint baseline = BaselineStore.getBaseline(driver, locator);
        HealingRequest req = new HealingRequest(driver, locator, Thread.currentThread().getStackTrace(),
                "clickOnElement", null, null, val, baseline != null ? baseline : fp);
        return HealingOrchestrator.get().heal(req);
    }

    // ───────────────────────── cases ─────────────────────────

    @Test(priority = 0)
    public void c0_controlLightDom() {
        String v = runCase("0 light DOM (control)", "/c0",
                page(panel(V1_ID, V1_CLS, V1_TXT)), page(panel(V2_ID, V2_CLS, V2_TXT_SAME)),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
        Assert.assertEquals(v, "CORRECT", "light-DOM control must heal");
    }

    @Test(priority = 1)
    public void c1_openShadow1() {
        runCase("1 open shadow x1", "/c1",
                page(shadowHost("order-panel", "open", panel(V1_ID, V1_CLS, V1_TXT))),
                page(shadowHost("order-panel", "open", panel(V2_ID, V2_CLS, V2_TXT_SAME))),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
    }

    @Test(priority = 2)
    public void c1b_openShadow1TextChanged() {
        runCase("1b open shadow x1 +text", "/c1b",
                page(shadowHost("order-panel", "open", panel(V1_ID, V1_CLS, V1_TXT))),
                page(shadowHost("order-panel", "open", panel(V2_ID, V2_CLS, "Place order"))),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
    }

    @Test(priority = 3)
    public void c1c_lightDomTextChanged_control() {
        runCase("1c light DOM +text (ctrl)", "/c1c",
                page(panel(V1_ID, V1_CLS, V1_TXT)), page(panel(V2_ID, V2_CLS, "Place order")),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
    }

    @Test(priority = 4)
    public void c2_nestedOpenShadow2() {
        runCase("2 open shadow x2 (nested)", "/c2",
                page(nestedShadow(panel(V1_ID, V1_CLS, V1_TXT))),
                page(nestedShadow(panel(V2_ID, V2_CLS, V2_TXT_SAME))),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
    }

    @Test(priority = 5)
    public void c3_closedShadow() {
        String v = runCase("3 closed shadow", "/c3",
                page(shadowHost("order-panel", "closed", panel(V1_ID, V1_CLS, V1_TXT))),
                page(shadowHost("order-panel", "closed", panel(V2_ID, V2_CLS, V2_TXT_SAME))),
                Map.of(), Map.of(), TOP, TOP, By.id(V1_ID), V2_ID);
        Assert.assertFalse(v.startsWith("WRONG"), "a closed root is unreachable; healing must never pick a light-DOM decoy: " + v);
    }

    @Test(priority = 6)
    public void c4_iframe1() {
        runCase("4 iframe x1", "/c4",
                page("<iframe id='pay' src='/c4f' width='600' height='300'></iframe>"),
                page("<iframe id='pay' src='/c4f' width='600' height='300'></iframe>"),
                Map.of("/c4f", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>"),
                Map.of("/c4f", "<html><body><main>" + panel(V2_ID, V2_CLS, V2_TXT_SAME) + "</main></body></html>"),
                frames("pay"), frames("pay"), By.id(V1_ID), V2_ID);
    }

    @Test(priority = 7)
    public void c4b_iframe1_secondIframeBefore() {
        // the target frame is the 2nd iframe in the page; an unrelated ad frame precedes it
        String top = page("<iframe id='ad' src='/c4ad' width='200' height='80'></iframe>"
                + "<iframe id='pay' src='/c4bf' width='600' height='300'></iframe>");
        runCase("4b iframe x1 (2nd frame)", "/c4b", top, top,
                Map.of("/c4ad", "<html><body><button id='ad-cta'>Submit order now</button></body></html>",
                        "/c4bf", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>"),
                Map.of("/c4bf", "<html><body><main>" + panel(V2_ID, V2_CLS, V2_TXT_SAME) + "</main></body></html>"),
                frames("pay"), frames("pay"), By.id(V1_ID), V2_ID);
    }

    @Test(priority = 7)
    public void c4t_iframe1_healCalledFromTopContext() {
        // capture inside the frame (as a test would), but the heal is requested while the driver is at the
        // top document (e.g. after a navigation reset the context): isolates enterIframeContext's own behaviour.
        String top = page("<iframe id='pay' src='/c4tf' width='600' height='300'></iframe>");
        Ctx captureCtx = frames("pay");
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        String[] row = {"4t iframe x1, heal@top", "", "", "", ""};
        String verdict;
        try {
            routes.put("/c4t", top);
            routes.put("/c4tf", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>");
            driver.get(base + "/c4t");
            captureCtx.enter().accept(driver);
            new ElementActions<>(driver).findWebElement(By.id(V1_ID), "clickOnElement");
            ElementFingerprint fp = BaselineStore.getBaseline(driver, By.id(V1_ID));
            row[1] = empties(fp);
            routes.put("/c4tf", "<html><body><main>" + panel(V2_ID, V2_CLS, V2_TXT_SAME) + "</main></body></html>");
            driver.switchTo().defaultContent();
            driver.get(base + "/c4t");
            row[2] = targetInPool(captureCtx, V2_ID) ? "yes" : "NO";
            driver.switchTo().defaultContent();
            HealOutcome out = heal(By.id(V1_ID), fp);
            String after = ctxName();
            if (out == null || out.element() == null) verdict = "ABSTAIN";
            else {
                String use;
                try { use = "usable@" + after + " id=" + idOf(out.element()); }
                catch (Exception e) { use = "UNUSABLE@" + after + " (" + e.getClass().getSimpleName() + ")"; }
                captureCtx.enter().accept(driver);
                String got = idOf(out.element());
                verdict = got.equals(V2_ID) ? "CORRECT" : "WRONG(" + got + ")";
                row[3] = verdict + " t" + out.tier() + String.format(" s=%.2f", out.score());
                driver.switchTo().defaultContent();
                String reuse = out.reconstructedLocator() == null ? "loc=null"
                        : "loc reuse@top=" + driver.findElements(out.reconstructedLocator()).size() + " hits";
                row[4] = use + "; " + reuse;
            }
            if (row[3].isEmpty()) row[3] = verdict;
        } catch (Exception e) {
            verdict = "EXCEPTION " + e.getClass().getSimpleName();
            row[3] = verdict + ": " + String.valueOf(e.getMessage()).split("\n")[0];
        } finally {
            try { driver.switchTo().defaultContent(); } catch (Exception ignored) {}
        }
        rows.add(row);
        verdicts.put(row[0], verdict);
    }

    @Test(priority = 7)
    public void c4d_enterIframeContextFromInsideTheFrame() {
        // direct probe of ElementFingerprint.enterIframeContext when the caller is already inside the frame
        routes.put("/c4d", page("<iframe id='pay' src='/c4df' width='600' height='300'></iframe>"));
        routes.put("/c4df", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>");
        driver.get(base + "/c4d");
        driver.switchTo().frame("pay");
        ElementFingerprint fp = ElementFingerprint.capture(driver, By.id(V1_ID), driver.findElement(By.id(V1_ID)));
        boolean entered = fp.enterIframeContext(driver);
        String ctxAfter = ctxName();
        driver.switchTo().defaultContent();
        boolean enteredFromTop = fp.enterIframeContext(driver);
        String ctxAfterTop = ctxName();
        driver.switchTo().defaultContent();
        rows.add(new String[]{"4d probe enterIframeCtx", "chain=" + fp.getIframeChain(), "-",
                "from-inside: " + entered + " ->" + ctxAfter, "from-top: " + enteredFromTop + " ->" + ctxAfterTop});
        Assert.assertTrue(enteredFromTop, "from the top document the recorded chain must be enterable");
    }

    @Test(priority = 8)
    public void c5_nestedIframe2() {
        runCase("5 iframe x2 (nested)", "/c5",
                page("<iframe id='outer' src='/c5o' width='700' height='400'></iframe>"),
                page("<iframe id='outer' src='/c5o' width='700' height='400'></iframe>"),
                Map.of("/c5o", "<html><body><div>Outer frame</div><iframe id='inner' src='/c5i' width='600' height='300'></iframe></body></html>",
                        "/c5i", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>"),
                Map.of("/c5i", "<html><body><main>" + panel(V2_ID, V2_CLS, V2_TXT_SAME) + "</main></body></html>"),
                frames("outer", "inner"), frames("outer", "inner"), By.id(V1_ID), V2_ID);
    }

    @Test(priority = 9)
    public void c5b_nestedIframe2_unnamed() {
        // same as 5 but the frames carry no id/name: the capture records ':index' entries
        String top = page("<iframe src='/c5bo' width='700' height='400'></iframe>");
        Ctx ctx = new Ctx(d -> { d.switchTo().defaultContent(); d.switchTo().frame(0); d.switchTo().frame(0); });
        runCase("5b iframe x2 (no ids)", "/c5b", top, top,
                Map.of("/c5bo", "<html><body><div>Outer frame</div><iframe src='/c5bi' width='600' height='300'></iframe></body></html>",
                        "/c5bi", "<html><body><main>" + panel(V1_ID, V1_CLS, V1_TXT) + "</main></body></html>"),
                Map.of("/c5bi", "<html><body><main>" + panel(V2_ID, V2_CLS, V2_TXT_SAME) + "</main></body></html>"),
                ctx, ctx, By.id(V1_ID), V2_ID);
    }

    @Test(priority = 10)
    public void c6_shadowInsideIframe() {
        runCase("6 open shadow in iframe", "/c6",
                page("<iframe id='pay' src='/c6f' width='600' height='300'></iframe>"),
                page("<iframe id='pay' src='/c6f' width='600' height='300'></iframe>"),
                Map.of("/c6f", "<html><body><main>" + shadowHost("order-panel", "open", panel(V1_ID, V1_CLS, V1_TXT)) + "</main></body></html>"),
                Map.of("/c6f", "<html><body><main>" + shadowHost("order-panel", "open", panel(V2_ID, V2_CLS, V2_TXT_SAME)) + "</main></body></html>"),
                frames("pay"), frames("pay"), By.id(V1_ID), V2_ID);
    }

    @Test(priority = 11)
    public void c7_spaRerender() {
        AISelfHealer.resetForSuite();
        BaselineStore.clear();
        String[] row = {"7 SPA re-render", "", "", "", ""};
        String script = "<script>document.addEventListener('click',function(ev){var b=ev.target.closest&&ev.target.closest('#" + V1_ID + "');"
                + "if(!b)return;var p=b.parentNode;var n=document.createElement('button');n.type='button';"
                + "n.id='" + V2_ID + "';n.className='" + V2_CLS + "';n.textContent='" + V2_TXT_SAME + "';"
                + "setTimeout(function(){p.removeChild(b);p.appendChild(n);},0);});</script>";
        routes.put("/c7", page(panel(V1_ID, V1_CLS, V1_TXT) + script));
        String verdict;
        try {
            driver.get(base + "/c7");
            ElementActions<WebDriver> actions = new ElementActions<>(driver);
            WebElement original = actions.findWebElement(By.id(V1_ID), "clickOnElement");
            ElementFingerprint fp = BaselineStore.getBaseline(driver, By.id(V1_ID));
            row[1] = empties(fp);
            original.click();
            Thread.sleep(150);
            String staleNote;
            try { original.click(); staleNote = "old ref still clickable?!"; }
            catch (org.openqa.selenium.StaleElementReferenceException se) { staleNote = "old ref Stale (expected)"; }
            row[2] = targetInPool(TOP, V2_ID) ? "yes" : "NO";
            HealOutcome out = heal(By.id(V1_ID), fp);
            if (out == null || out.element() == null) verdict = "ABSTAIN";
            else {
                String got = idOf(out.element());
                verdict = got.equals(V2_ID) ? "CORRECT" : "WRONG(" + got + ")";
                row[3] = verdict + " t" + out.tier() + String.format(" s=%.2f", out.score());
            }
            if (row[3].isEmpty()) row[3] = verdict;
            // production action path on the same broken locator (cache + click)
            String actionNote;
            try { actions.clickOnElement(By.id(V1_ID)); actionNote = "clickOnElement(By) ok"; }
            catch (Exception e) { actionNote = "clickOnElement(By) " + e.getClass().getSimpleName(); }
            row[4] = staleNote + "; " + actionNote;
        } catch (Exception e) {
            verdict = "EXCEPTION " + e.getClass().getSimpleName();
            row[3] = verdict;
        }
        rows.add(row);
        verdicts.put(row[0], verdict);
    }
}

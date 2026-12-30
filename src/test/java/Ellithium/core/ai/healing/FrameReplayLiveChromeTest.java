package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.internal.BrowserScripts;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import com.sun.net.httpserver.HttpServer;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.By;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.testng.Assert.*;

/**
 * Real headless Chrome: the frame scripts and the frame-aware replay of a cached iframe heal on real documents (same-origin, nested,
 * cross-origin, detached, shifted by an injected frame), SUGGEST_ONLY, and display:contents in the harvest and the accessible name.
 * Pages come from a loopback server: 127.0.0.1 (top and same-origin frames) and localhost (a different origin).
 */
public class FrameReplayLiveChromeTest {

    private HttpServer server;
    private ChromeDriver driver;
    private String same, cross;

    private static final String TOP = "<html><body><h1>Shop</h1><button id='pay'>Top pay</button>"
            + "<iframe id='f-a' name='promo' src='/frame-a' width='400' height='200'></iframe>"
            + "<iframe id='f-b' name='checkout' src='/frame-b' width='400' height='200'></iframe>"
            + "<iframe id='f-x' name='partner' src='CROSS/frame-x' width='400' height='200'></iframe>"
            + "<div style='display:contents' id='dc'><button id='dc-btn'>Checkout now</button></div>"
            + "<label style='display:contents' for='dc-in'>Postcode</label><input id='dc-in'>"
            + "</body></html>";

    @BeforeClass
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        same = "http://127.0.0.1:" + port;
        cross = "http://localhost:" + port;
        Map<String, String> pages = Map.of(
                "/top", TOP.replace("CROSS", cross),
                "/frame-a", "<html><body><p>Promo</p><button id='pay'>Promo pay</button>"
                        + "<iframe id='f-a-inner' name='inner' src='/frame-inner' width='300' height='120'></iframe></body></html>",
                "/frame-inner", "<html><body><button id='deep'>Deep</button></body></html>",
                "/frame-b", "<html><body><form><button id='pay'>Pay now</button></form></body></html>",
                "/frame-x", "<html><body><button id='pay'>Partner pay</button></body></html>");
        server.createContext("/", ex -> {
            String body = pages.getOrDefault(ex.getRequestURI().getPath(), "<html><body>none</body></html>");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1400,1000");
        driver = new ChromeDriver(o);
        AIConfigLoader.initialize();
    }

    @AfterClass(alwaysRun = true)
    public void stop() {
        if (driver != null) driver.quit();
        if (server != null) server.stop(0);
    }

    @BeforeMethod
    public void freshPage() {
        driver.switchTo().defaultContent();
        driver.get(same + "/top");
        driver.switchTo().frame(1);   // wait until the frames have loaded
        new org.openqa.selenium.support.ui.WebDriverWait(driver, java.time.Duration.ofSeconds(10))
                .until(d -> !d.findElements(By.id("pay")).isEmpty());
        driver.switchTo().defaultContent();
    }

    private boolean inTop() {
        return Boolean.TRUE.equals(driver.executeScript("return window === window.top;"));
    }

    private String identityOf(List<Long> path) {
        driver.switchTo().defaultContent();
        for (Long i : path) driver.switchTo().frame(i.intValue());
        String id = HealingOrchestrator.frameIdentity(driver);
        driver.switchTo().defaultContent();
        return id;
    }

    // ───────────── frame scripts on real documents ─────────────

    @Test
    public void frameTreeListsSameOriginFramesAndSkipsTheCrossOriginOne() {
        List<List<Long>> tree = HealingOrchestrator.parseFrameTree(driver.executeScript(HealingOrchestrator.FRAME_TREE_SCRIPT, 3));
        assertTrue(tree.contains(List.of(0L)) && tree.contains(List.of(1L)), tree.toString());
        assertTrue(tree.contains(List.of(0L, 0L)), "nested same-origin frame: " + tree);
        assertFalse(tree.contains(List.of(2L)), "the cross-origin frame cannot be read and is skipped: " + tree);
    }

    @Test
    public void callerPositionAndIdentityInNestedAndCrossOriginFrames() {
        driver.switchTo().frame(0).switchTo().frame(0);
        HealingOrchestrator.FramePosition nested = HealingOrchestrator.callerFramePosition(driver);
        assertEquals(nested.path(), List.of(0L, 0L));
        assertEquals(nested.topFrames(), 3);
        assertEquals(HealingOrchestrator.frameIdentity(driver), "3|inner|" + same + "/frame-inner");
        driver.switchTo().defaultContent();
        driver.switchTo().frame(2);
        assertEquals(HealingOrchestrator.frameIdentity(driver), "3|partner|" + cross + "/frame-x",
                "identity is readable inside a cross-origin frame (its own location, the top's frame count)");
        driver.switchTo().defaultContent();
        assertEquals(HealingOrchestrator.callerFramePosition(driver).path(), List.of());
    }

    // ───────────── replay of a cached iframe heal ─────────────

    @Test
    public void topDocumentCallerGetsTheFramesElementNotItsOwn() {
        String identity = identityOf(List.of(1L));
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(driver, HealingOrchestrator.callerFramePosition(driver),
                By.id("pay"), List.of(1L), identity, 0.93);
        assertNotNull(out);
        assertEquals(out.element().getText(), "Pay now", "the checkout frame's button, not the top document's 'Top pay'");
        assertFalse(inTop(), "the action runs in the element's frame (the action layer returns the caller afterwards)");
    }

    @Test
    public void callerInsideTheSameFrameIsServedWithoutSwitching() {
        String identity = identityOf(List.of(1L));
        driver.switchTo().frame(1);
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(driver, HealingOrchestrator.callerFramePosition(driver),
                By.id("pay"), List.of(1L), identity, 0.93);
        assertNotNull(out);
        assertEquals(out.element().getText(), "Pay now");
    }

    @Test
    public void injectedAdFrameShiftsTheIndexAndTheReplayIsRefused() {
        String identity = identityOf(List.of(1L));
        // an ad frame inserted first: index 1 now names the promo frame, which also has exactly one id=pay (the dangerous case)
        driver.executeScript("var f=document.createElement('iframe');f.name='ad';f.width=300;f.height=100;"
                + "f.srcdoc='<p>Ad</p>';document.body.insertBefore(f, document.body.firstChild);");
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(driver, HealingOrchestrator.callerFramePosition(driver),
                By.id("pay"), List.of(1L), identity, 0.93);
        assertNull(out, "the document at index 1 is no longer the cached frame");
        assertTrue(inTop(), "the caller is back in its own document for the fresh heal");
    }

    @Test
    public void detachedFrameFallsBackToAFreshHealInTheCallersDocument() {
        String identity = identityOf(List.of(2L));
        driver.executeScript("document.getElementById('f-x').remove();");
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(driver, HealingOrchestrator.callerFramePosition(driver),
                By.id("pay"), List.of(2L), identity, 0.93);
        assertNull(out);
        assertTrue(inTop());
        assertEquals(driver.findElement(By.id("pay")).getText(), "Top pay", "the driver still works in the caller's document");
    }

    @Test
    public void suggestOnlyNeverEntersAFrame() {
        By broken = By.id("pay-old");
        try (MockedStatic<BaselineStore> store = Mockito.mockStatic(BaselineStore.class)) {
            store.when(() -> BaselineStore.getBaseline(Mockito.anyString())).thenReturn(new ElementFingerprint());
            AISelfHealer.resetForSuite();
            double saved = AIConfigLoader.getConfidenceThreshold();
            AIConfigLoader.setConfidenceThreshold(0.70);
            try {
                AISelfHealer.cacheHealedLocator(driver, broken, By.id("pay"), 0.93, null, List.of(1L), identityOf(List.of(1L)));
                HealingOrchestrator.FramePosition top = HealingOrchestrator.callerFramePosition(driver);
                assertNull(HealingOrchestrator.framedEntryFor(HealingStrategy.SUGGEST_ONLY, top, driver, broken));
                assertTrue(inTop(), "no frame switch under SUGGEST_ONLY");
                assertNull(AISelfHealer.getCachedHealedLocator(driver, broken), "never handed to the caller's frame");
                assertNotNull(HealingOrchestrator.framedEntryFor(HealingStrategy.HEAL_AND_CONTINUE, top, driver, broken));
            } finally {
                AIConfigLoader.setConfidenceThreshold(saved);
                AISelfHealer.resetForSuite();
            }
        }
    }

    // ───────────── display:contents ─────────────

    @Test
    public void displayContentsWrappersDoNotHideTheirChildren() {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pool = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        assertTrue(pool.stream().anyMatch(m -> "dc-btn".equals(m.get("id"))), "a button inside a display:contents wrapper is harvested");
        Object name = driver.executeScript(BrowserScripts.AX_CORE_JS + "\nreturn __axName(arguments[0]);", driver.findElement(By.id("dc-in")));
        assertEquals(name, "Postcode", "a display:contents label still names its control");
        Object btn = driver.executeScript(BrowserScripts.AX_CORE_JS + "\nreturn __axName(arguments[0]);", driver.findElement(By.id("dc-btn")));
        assertEquals(btn, "Checkout now");
    }
}

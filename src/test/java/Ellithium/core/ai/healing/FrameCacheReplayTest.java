package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.testng.Assert.*;

/**
 * A cached heal of an element inside an iframe is replayed only by the frame-aware path: never handed to a lookup in the caller's frame
 * (where the same locator can match a different element of the caller's document), only after the frame is verified to be the document
 * the heal was cached in, and never under SUGGEST_ONLY.
 */
public class FrameCacheReplayTest {

    private static final By BROKEN = By.id("pay-old");
    private static final String IDENTITY = "2|checkout|https://pay.test/frame";

    private double savedThreshold;
    private MockedStatic<BaselineStore> store;

    @BeforeMethod
    public void setUp() {
        AIConfigLoader.initialize();
        savedThreshold = AIConfigLoader.getConfidenceThreshold();
        AIConfigLoader.setConfidenceThreshold(0.70);
        AISelfHealer.resetForSuite();
        store = Mockito.mockStatic(BaselineStore.class);
        // warm: the broken locator has a recorded baseline on this page (only warm heals are ever replayed)
        store.when(() -> BaselineStore.getBaseline(Mockito.anyString())).thenReturn(new ElementFingerprint());
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        store.close();
        AIConfigLoader.setConfidenceThreshold(savedThreshold);
        AISelfHealer.resetForSuite();
    }

    private static WebDriver topPage() {
        WebDriver d = mock(WebDriver.class);
        Mockito.when(d.getCurrentUrl()).thenReturn("https://shop.test/checkout");
        return d;
    }

    @Test
    public void iframeHealIsNeverHandedToTheCallersFrame() {
        WebDriver driver = topPage();
        AISelfHealer.cacheHealedLocator(driver, BROKEN, By.id("pay"), 0.93, null, List.of(1L), IDENTITY);
        assertNull(AISelfHealer.getCachedHealedLocator(driver, BROKEN),
                "the caller's frame may hold its own id=pay: an iframe heal is not a caller-frame lookup");
        AISelfHealer.CachedLocator framed = AISelfHealer.framedCacheEntry(driver, BROKEN);
        assertNotNull(framed);
        assertEquals(framed.newLocator, By.id("pay"));
        assertEquals(framed.framePath, List.of(1L));
        assertEquals(framed.frameIdentity, IDENTITY);
    }

    @Test
    public void ordinaryHealStillReplaysInTheCallersFrame() {
        WebDriver driver = topPage();
        AISelfHealer.cacheHealedLocator(driver, BROKEN, By.id("pay"), 0.93, null);
        assertEquals(AISelfHealer.getCachedHealedLocator(driver, BROKEN), By.id("pay"));
        assertNull(AISelfHealer.framedCacheEntry(driver, BROKEN));
    }

    @Test
    public void suggestOnlyNeverSelectsAFramedReplaySoNoFrameIsEntered() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        Mockito.when(page.driver.getCurrentUrl()).thenReturn("https://shop.test/checkout");
        AISelfHealer.cacheHealedLocator(page.driver, BROKEN, By.id("pay"), 0.93, null, List.of(1L), IDENTITY);
        HealingOrchestrator.FramePosition top = new HealingOrchestrator.FramePosition(List.of(), 2);
        assertNull(HealingOrchestrator.framedEntryFor(HealingStrategy.SUGGEST_ONLY, top, page.driver, BROKEN));
        assertNull(HealingOrchestrator.framedEntryFor(HealingStrategy.DISABLED, top, page.driver, BROKEN));
        assertEquals(page.switches, 0, "no frame switch happened");
        assertEquals(page.path, List.of());
        assertNotNull(HealingOrchestrator.framedEntryFor(HealingStrategy.HEAL_AND_CONTINUE, top, page.driver, BROKEN));
    }

    @Test
    public void shiftedIframeIsNotTrustedAndTheCallerIsRestored() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(), List.of(List.of(0L), List.of(1L), List.of(2L)));
        WebElement ad = mock(WebElement.class);
        page.finder = p -> List.of(ad);   // a single id=pay exists in whatever document now sits at index 1
        // an ad frame was inserted above: index 1 is now another document (3 top frames, different name and URL)
        page.identity = p -> List.of(3L, "ad-slot", "https://ads.test/banner");
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(page.driver, new HealingOrchestrator.FramePosition(List.of(), 3),
                By.id("pay"), List.of(1L), IDENTITY, 0.93);
        assertNull(out, "a frame that is no longer the cached document is never trusted");
        assertEquals(page.path, List.of(), "the caller is back in its own frame for the full heal");
    }

    @Test
    public void unchangedIframeIsReplayedWithOneLookup() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        WebElement pay = mock(WebElement.class);
        page.finder = p -> p.equals(List.of(1L)) ? List.of(pay) : List.of();
        page.identity = p -> p.equals(List.of(1L)) ? List.of(2L, "checkout", "https://pay.test/frame") : null;
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(page.driver, new HealingOrchestrator.FramePosition(List.of(), 2),
                By.id("pay"), List.of(1L), IDENTITY, 0.93);
        assertNotNull(out);
        assertSame(out.element(), pay);
        assertEquals(page.path, List.of(1L), "the action runs where the element lives");
    }

    @Test
    public void callerAlreadyInTheFrameIsServedWithoutAnySwitch() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(1L), List.of(List.of(0L), List.of(1L)));
        WebElement pay = mock(WebElement.class);
        page.finder = p -> List.of(pay);
        page.identity = p -> List.of(2L, "checkout", "https://pay.test/frame");
        HealOutcome out = HealingOrchestrator.reuseFramedHeal(page.driver, new HealingOrchestrator.FramePosition(List.of(1L), 2),
                By.id("pay"), List.of(1L), IDENTITY, 0.93);
        assertNotNull(out, "a same-frame iframe heal is served here now that the caller-frame path no longer hands it out");
        assertSame(out.element(), pay);
        assertEquals(page.switches, 0);
    }

    @Test
    public void unknownIdentityIsNeverReplayed() {
        CrossFrameHealingTest.FramePage page = new CrossFrameHealingTest.FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        page.finder = p -> List.of(mock(WebElement.class));
        assertNull(HealingOrchestrator.reuseFramedHeal(page.driver, new HealingOrchestrator.FramePosition(List.of(), 2),
                By.id("pay"), List.of(1L), null, 0.93));
        assertEquals(page.switches, 0, "nothing to verify against: no switch at all");
        assertNull(HealingOrchestrator.frameIdentityOf(List.of("x", "y")));
        assertEquals(HealingOrchestrator.frameIdentityOf(List.of(2L, "n", "https://p.test/a;token=s3/b")), "2|n|https://p.test/a;token=[REDACTED]/b");
    }
}

package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

/**
 * What the healed-locator cache may hold: set-heal overrides respect the same confidence floor as ordinary heal caching, and only a warm heal
 * (decided against a recorded baseline of the broken locator) is ever replayed; a cold-start guess is healed afresh on every lookup.
 */
public class AISelfHealerCacheFloorTest {

    private double savedThreshold;
    private WebDriver driver;
    private MockedStatic<BaselineStore> store;
    private final By broken = By.cssSelector(".old-price");

    @BeforeMethod
    public void setUp() {
        AIConfigLoader.initialize();
        savedThreshold = AIConfigLoader.getConfidenceThreshold();
        AIConfigLoader.setConfidenceThreshold(0.70);
        driver = Mockito.mock(WebDriver.class);
        Mockito.when(driver.getCurrentUrl()).thenReturn("http://app.test/page");
        AISelfHealer.resetForSuite();
        store = Mockito.mockStatic(BaselineStore.class);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        store.close();
        AIConfigLoader.setConfidenceThreshold(savedThreshold);
        AISelfHealer.resetForSuite();
    }

    private void warm() {
        store.when(() -> BaselineStore.getBaseline("http://app.test/page##" + broken)).thenReturn(new ElementFingerprint());
    }

    @Test
    public void overrideBelowFloorIsNotCached() {
        warm();
        AISelfHealer.overrideHealedLocator(driver, broken, By.cssSelector("span.price"), 0.40, null);
        Assert.assertNull(AISelfHealer.getCachedHealedLocator(driver, broken),
                "a weak anchor must not install a repeating set selector");
    }

    @Test
    public void overrideAtOrAboveFloorReplacesExistingEntry() {
        warm();
        AISelfHealer.cacheHealedLocator(driver, broken, By.id("anchor"), 0.90, null);
        AISelfHealer.overrideHealedLocator(driver, broken, By.cssSelector("span.price"), 0.90, null);
        Assert.assertEquals(AISelfHealer.getCachedHealedLocator(driver, broken), By.cssSelector("span.price"));
    }

    @Test
    public void aColdStartHealIsNeverReplayed() {
        // no baseline of the broken locator on this page: the heal was a guess from the locator text alone
        AISelfHealer.cacheHealedLocator(driver, broken, By.id("anchor"), 0.92, null);
        AISelfHealer.overrideHealedLocator(driver, broken, By.cssSelector("span.price"), 0.92, null);
        Assert.assertNull(AISelfHealer.getCachedHealedLocator(driver, broken), "cold-start heals are healed afresh, never replayed");
    }

    @Test
    public void aWarmHealIsReplayed() {
        warm();
        AISelfHealer.cacheHealedLocator(driver, broken, By.id("anchor"), 0.92, null);
        Assert.assertEquals(AISelfHealer.getCachedHealedLocator(driver, broken), By.id("anchor"));
    }

    @Test
    public void aHealWhoseClickBehavedDifferentlyIsNeverCachedAgain() {
        warm();
        try {
            Ellithium.core.ai.HealingTelemetryStore.record(2, broken.toString(), "By.id: anchor", 0.92, true, null, "CLICKABLE");
            Ellithium.core.ai.HealingTelemetryStore.recordEffectCheck(broken.toString(), false, "url differs");
            AISelfHealer.cacheHealedLocator(driver, broken, By.id("anchor"), 0.92, null);
            Assert.assertNull(AISelfHealer.getCachedHealedLocator(driver, broken), "a SUSPICIOUS heal is healed afresh");
        } finally {
            Ellithium.core.ai.HealingTelemetryStore.clear();
        }
    }
}

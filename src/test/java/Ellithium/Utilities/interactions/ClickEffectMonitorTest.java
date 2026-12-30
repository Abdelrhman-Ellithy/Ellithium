package Ellithium.Utilities.interactions;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.Utilities.interactions.ClickEffectMonitor.Effect;
import Ellithium.Utilities.interactions.ClickEffectMonitor.Learned;
import Ellithium.Utilities.interactions.ClickEffectMonitor.Snapshot;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.healing.BaselineStore;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;

/** Post-heal effect check: effect comparison, learning rules, bounded wait, and one end-to-end flag in headless Chrome. */
public class ClickEffectMonitorTest {

    private static Snapshot snap(String url, int dialogs, int windows) {
        return new Snapshot(url, dialogs, windows);
    }

    @Test
    public void effectsAreDerivedFromBeforeAndAfterState() {
        Effect e = Effect.between(snap("https://a.test/list", 0, 1), snap("https://a.test/item", 1, 2));
        Assert.assertTrue(e.navigated() && e.dialogOpened() && e.newWindow());
        Effect none = Effect.between(snap("https://a.test/list", 1, 1), snap("https://a.test/list", 1, 1));
        Assert.assertFalse(none.any());
        Effect closedDialog = Effect.between(snap("https://a.test/list", 1, 1), snap("https://a.test/list", 0, 1));
        Assert.assertFalse(closedDialog.dialogOpened(), "only an increase counts as opening a dialog");
    }

    @Test
    public void sameEffectMatchesAndEveryDifferenceIsNamed() {
        Effect toCart = new Effect("https://a.test/cart", true, false, false);
        Assert.assertTrue(new Effect("https://a.test/cart", true, false, false).differencesFrom(toCart).isEmpty());

        List<String> elsewhere = new Effect("https://a.test/help", true, false, false).differencesFrom(toCart);
        Assert.assertEquals(elsewhere.size(), 1);
        Assert.assertTrue(elsewhere.get(0).contains("/cart") && elsewhere.get(0).contains("/help"), elsewhere.toString());

        List<String> stayed = new Effect("https://a.test/list", false, true, false).differencesFrom(toCart);
        Assert.assertEquals(stayed.size(), 2, stayed.toString());

        Effect stay = new Effect("https://a.test/list", false, false, false);
        Assert.assertTrue(new Effect("https://a.test/other", false, false, false).differencesFrom(stay).isEmpty(),
                "without navigation the after-URL is not compared");
        Assert.assertEquals(new Effect("https://a.test/list", false, false, true).differencesFrom(stay).size(), 1);
    }

    @Test
    public void visibleEffectIsTrustedAtOnceButNoEffectNeedsTwoAgreeingObservations() {
        Effect nav = new Effect("https://a.test/next", true, false, false);
        Effect none = new Effect("https://a.test/list", false, false, false);
        Assert.assertTrue(new Learned(nav, 1, false).usable());
        Learned quiet = new Learned(none, 1, false);
        Assert.assertFalse(quiet.usable());
        Assert.assertTrue(quiet.observe(none).usable());
        Learned flaky = quiet.observe(nav);
        Assert.assertTrue(flaky.unstable() && !flaky.usable() && flaky.settled(), "disagreeing observations are never used");
    }

    @Test
    public void awaitStopsAsSoonAsTheExpectedNavigationShows() {
        Snapshot before = snap("https://a.test/list", 0, 1);
        Effect expected = new Effect("https://a.test/next", true, false, false);
        Iterator<Snapshot> states = List.of(before, before, snap("https://a.test/next", 0, 1)).iterator();
        long t0 = System.nanoTime();
        Effect seen = ClickEffectMonitor.awaitEffect(() -> states.hasNext() ? states.next() : null, before, expected, 1500, 10, 450);
        Assert.assertEquals(seen, expected);
        Assert.assertTrue((System.nanoTime() - t0) / 1_000_000L < 400, "returned early");
    }

    @Test
    public void awaitIsBoundedAndReportsTheLastObservedEffect() {
        Snapshot before = snap("https://a.test/list", 0, 1);
        Effect expected = new Effect("https://a.test/next", true, false, false);
        long t0 = System.nanoTime();
        Effect seen = ClickEffectMonitor.awaitEffect(() -> before, before, expected, 200, 20, 100);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        Assert.assertFalse(seen.any());
        Assert.assertTrue(ms <= 400, "bounded wait, took " + ms + " ms");
        Assert.assertNull(ClickEffectMonitor.awaitEffect(() -> null, before, expected, 50, 10, 20), "unreadable state = unknown");
    }

    @Test
    public void expectedNoEffectWaitsTheQuietPeriodAndReturnsAnUnexpectedEffectAtOnce() {
        Snapshot before = snap("https://a.test/list", 0, 1);
        Effect none = new Effect("https://a.test/list", false, false, false);
        long t0 = System.nanoTime();
        Assert.assertFalse(ClickEffectMonitor.awaitEffect(() -> before, before, none, 1500, 10, 80).any());
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        Assert.assertTrue(ms >= 80 && ms < 600, "quiet period honoured, took " + ms + " ms");
        Effect dialog = ClickEffectMonitor.awaitEffect(() -> snap("https://a.test/list", 1, 1), before, none, 1500, 10, 80);
        Assert.assertTrue(dialog.dialogOpened());
    }

    // ── headless Chrome: learn a link's navigation, then flag a "healed" element that goes elsewhere ──

    private WebDriver driver;
    private Path dir;
    private HealingStrategy savedStrategy;
    private String savedDiskProperty;

    @BeforeClass
    public void start() throws Exception {
        savedDiskProperty = System.getProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, "true");
        Field f = AIConfigLoader.class.getDeclaredField("healingStrategy");
        f.setAccessible(true);
        savedStrategy = (HealingStrategy) f.get(null);
        f.set(null, HealingStrategy.HEAL_AND_CONTINUE);

        dir = Files.createTempDirectory("click-effect");
        Files.writeString(dir.resolve("home.html"), "<html><body><a id=\"go\" href=\"cart.html\">Cart</a> "
                + "<a id=\"help\" href=\"help.html\">Help</a> <a id=\"cart2\" href=\"cart.html\">Basket</a></body></html>");
        Files.writeString(dir.resolve("cart.html"), "<html><body><h1>Cart</h1></body></html>");
        Files.writeString(dir.resolve("help.html"), "<html><body><h1>Help</h1></body></html>");
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage");
        driver = new ChromeDriver(o);
    }

    @AfterClass(alwaysRun = true)
    public void stop() throws Exception {
        if (driver != null) driver.quit();
        Field f = AIConfigLoader.class.getDeclaredField("healingStrategy");
        f.setAccessible(true);
        f.set(null, savedStrategy);
        if (savedDiskProperty == null) System.clearProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        else System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, savedDiskProperty);
    }

    private void home() {
        driver.get(dir.resolve("home.html").toUri().toString());
    }

    private HealingTelemetryStore.TelemetryRecord lastRecordFor(String broken) {
        List<HealingTelemetryStore.TelemetryRecord> all = HealingTelemetryStore.getAllRecords();
        for (int i = all.size() - 1; i >= 0; i--) {
            if (broken.equals(all.get(i).brokenLocator)) return all.get(i);
        }
        return null;
    }

    @Test
    public void aHealedClickThatNavigatesElsewhereIsFlaggedAndOneThatMatchesIsNot() {
        By go = By.id("go");
        home();
        new ElementActions<>(driver).clickOnElement(go);          // healthy click: navigation learned
        Assert.assertTrue(driver.getCurrentUrl().endsWith("cart.html"));

        // A heal of By.id("go") that picked the wrong link.
        home();
        HealingTelemetryStore.record(2, go.toString(), "By.id: help", 0.8, true);
        WebElement wrong = driver.findElement(By.id("help"));
        ClickEffectMonitor.markHealed(wrong, go, By.id("help"));
        ClickEffectMonitor.click(driver, go, wrong);
        HealingTelemetryStore.TelemetryRecord flagged = lastRecordFor(go.toString());
        Assert.assertEquals(flagged.getEffectCheck(), "mismatch");
        Assert.assertTrue(flagged.getEffectDetail().contains("cart.html") && flagged.getEffectDetail().contains("help.html"), flagged.getEffectDetail());

        // A heal that picked an equivalent link: same navigation, no flag on its own record.
        home();
        HealingTelemetryStore.record(2, go.toString(), "By.id: cart2", 0.9, true);
        WebElement right = driver.findElement(By.id("cart2"));
        ClickEffectMonitor.markHealed(right, go, By.id("cart2"));
        ClickEffectMonitor.click(driver, go, right);
        Assert.assertEquals(lastRecordFor(go.toString()).getEffectCheck(), "match");
    }

    @Test
    public void aHealedClickWithoutALearnedEffectIsUnknownAndNotDelayed() {
        By never = By.id("never-clicked-before");
        home();
        HealingTelemetryStore.record(2, never.toString(), "By.id: help", 0.8, true);
        WebElement el = driver.findElement(By.id("help"));
        ClickEffectMonitor.markHealed(el, never, By.id("help"));
        ClickEffectMonitor.click(driver, never, el);
        Assert.assertTrue(driver.getCurrentUrl().endsWith("help.html"), "the click itself always happens");
        Assert.assertNull(lastRecordFor(never.toString()).getEffectCheck());
    }
}

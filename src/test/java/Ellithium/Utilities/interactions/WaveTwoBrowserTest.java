package Ellithium.Utilities.interactions;

import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Browser behaviour of the release clean-up: the action API records baselines (and skips a repeat of the same node), the shadow-DOM
 * fallback finds elements in open and closed roots in one pass, and an unsuccessful heal leaves the driver in the caller's frame.
 */
public class WaveTwoBrowserTest extends ArenaBaseTest {

    private String diskProperty;

    @BeforeMethod
    public void freshStore() {
        diskProperty = System.getProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, "true");
        BaselineStore.clear();
    }

    @org.testng.annotations.AfterMethod(alwaysRun = true)
    public void restoreStore() {
        // the property is JVM-wide: leaving it set would switch baseline persistence off for every later test
        if (diskProperty == null) System.clearProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        else System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, diskProperty);
        BaselineStore.clear();
    }

    private void open(String html) {
        driver.switchTo().defaultContent();
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
    }

    @Test
    public void actionApiRecordsTheBaselineOfTheUsersOwnLocator() {
        open("<html><body><main><h2>Profile</h2><label for='n'>Name</label><input id='n' name='fullName' placeholder='Full name'>"
                + "<button id='save' type='button'>Save profile</button></main></body></html>");
        By save = By.id("save");
        Assert.assertNull(BaselineStore.getBaseline(driver, save), "nothing captured yet");
        Assert.assertEquals(elementActions.getText(save, SHORT, POLL), "Save profile");
        ElementFingerprint fp = BaselineStore.getBaseline(driver, save);
        Assert.assertNotNull(fp, "a read through the action API records the baseline (it used to stay cold)");
        Assert.assertEquals(fp.getTagName(), "button");

        By name = By.id("n");
        elementActions.sendData(name, "Ada", SHORT, POLL);
        Assert.assertNotNull(BaselineStore.getBaseline(driver, name), "typing records the baseline too");
    }

    @Test
    public void aRepeatedActionOnTheSameNodeIsNotCapturedAgain() {
        open("<html><body><button id='go' type='button'>Go</button></body></html>");
        By go = By.id("go");
        elementActions.getText(go, SHORT, POLL);
        ElementFingerprint first = BaselineStore.getBaseline(driver, go);
        Assert.assertNotNull(first);
        long seen = first.getLastSeenEpoch();
        try { Thread.sleep(20); } catch (InterruptedException ignored) { }
        elementActions.getText(go, SHORT, POLL);
        Assert.assertEquals(BaselineStore.getBaseline(driver, go).getLastSeenEpoch(), seen,
                "the same node moments later is not captured again (no extra round trip)");

        open("<html><body><button id='go' type='button'>Go</button></body></html>");   // a new document: a new node
        elementActions.getText(go, SHORT, POLL);
        Assert.assertTrue(BaselineStore.getBaseline(driver, go).getLastSeenEpoch() >= seen, "a new node is captured");
    }

    @Test
    public void shadowFallbackFindsOpenAndClosedRootsAndNothingElseQuickly() {
        open("<html><body><div id='plain'>x</div><open-card id='oc'></open-card><closed-card id='cc'></closed-card><script>"
                + "customElements.define('open-card', class extends HTMLElement { constructor(){ super();"
                + " this.attachShadow({mode:'open'}).innerHTML = \"<button class='in-open'>Open</button>\"; } });"
                + "customElements.define('closed-card', class extends HTMLElement { constructor(){ super();"
                + " this.attachShadow({mode:'closed'}).innerHTML = \"<button class='in-closed'>Closed</button>\"; } });"
                + "</script></body></html>");
        WebElement inOpen = ShadowDomResolver.findElement(driver, By.cssSelector("button.in-open"));
        Assert.assertNotNull(inOpen, "open root searched in the one-script pass");
        Assert.assertEquals(inOpen.getText(), "Open");

        List<WebElement> inClosed = ShadowDomResolver.findNativeShadowElements(driver, "button.in-closed", true);
        boolean driverExposesClosedRoots;
        try {
            driver.findElement(By.id("cc")).getShadowRoot();
            driverExposesClosedRoots = true;
        } catch (WebDriverException e) {
            driverExposesClosedRoots = false;
        }
        if (driverExposesClosedRoots) {
            Assert.assertEquals(inClosed.size(), 1, "a closed root on a custom element is still probed natively");
        }

        long t0 = System.nanoTime();
        Assert.assertTrue(ShadowDomResolver.findNativeShadowElements(driver, "button.nowhere", false).isEmpty());
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        Assert.assertTrue(ms < 2_000, "a miss costs one script plus the custom-element probes, not one round trip per element: " + ms + " ms");
    }

    @Test
    public void anUnsuccessfulHealLeavesTheDriverInTheCallersFrame() {
        String inner = "<html><body><p id='inside'>inside the frame</p></body></html>";
        open("<html><body><h1>Top</h1><iframe id='f' srcdoc=\"" + inner.replace("\"", "&quot;") + "\"></iframe></body></html>");
        driver.switchTo().frame("f");
        Assert.assertEquals(driver.findElement(By.id("inside")).getText(), "inside the frame");
        try {
            elementActions.findWebElement(By.id("does-not-exist-anywhere"));
        } catch (WebDriverException expected) {
            // no heal: the lookup fails
        }
        Assert.assertEquals(js("return window.frameElement ? window.frameElement.id : 'top';"), "f",
                "after a failed heal the next step still runs inside the caller's frame");
        Assert.assertFalse(driver.findElements(By.id("inside")).isEmpty());
    }

    @Test
    public void aColdStartHealNeverBecomesTheLocatorsFirstBaseline() {
        open("<html><body><button id='go' type='button'>Go now</button></body></html>");
        By broken = By.cssSelector("#gone-button");
        WebElement guess = driver.findElement(By.id("go"));
        BaselineStore.capture(driver, broken, guess, 0.92, 1);
        Assert.assertNull(BaselineStore.getBaseline(driver, broken), "a cold-start heal must not create a baseline (later lookups would be falsely warm)");
        BaselineStore.capture(driver, broken, guess);           // the user's own working locator starts the history
        Assert.assertNotNull(BaselineStore.getBaseline(driver, broken));
        BaselineStore.capture(driver, broken, guess, 0.92, 1);  // a heal may extend an existing history
        Assert.assertNotNull(BaselineStore.getBaseline(driver, broken));
    }
}

package Ellithium.Utilities.interactions;

import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
import org.openqa.selenium.TimeoutException;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Live browser proof that the wait, mouse and shadow-fallback success paths record the baseline of the user's own locator
 * (they used to leave it cold), that a timed-out wait records nothing, and that a shadow-DOM hit is stored under its own
 * locator without touching the baseline of a light-DOM locator.
 */
public class WarmCoverageBrowserTest extends ArenaBaseTest {

    private String diskProperty;

    @BeforeMethod
    public void freshStore() {
        diskProperty = System.getProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, "true");
        BaselineStore.clear();
    }

    @AfterMethod(alwaysRun = true)
    public void restoreStore() {
        if (diskProperty == null) System.clearProperty(BaselineStore.DISABLE_DISK_PROPERTY);
        else System.setProperty(BaselineStore.DISABLE_DISK_PROPERTY, diskProperty);
        BaselineStore.clear();
    }

    private void open(String html) {
        driver.switchTo().defaultContent();
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
    }

    private ElementFingerprint baseline(By locator) {
        return BaselineStore.getBaseline(driver, locator);
    }

    @Test
    public void waitsRecordTheBaselineOfTheElementTheyReturn() {
        open("<html><body><main>"
                + "<button id='late' type='button' style='display:none'>Continue</button>"
                + "<a id='help' href='/help'>Help centre</a>"
                + "<p id='status'>Loading</p>"
                + "<input id='q' name='query' placeholder='Search'>"
                + "<script>setTimeout(function(){document.getElementById('late').style.display='inline-block';},700);"
                + "setTimeout(function(){document.getElementById('status').textContent='Ready';},700);</script>"
                + "</main></body></html>");
        By late = By.id("late"), help = By.id("help"), status = By.id("status"), query = By.id("q");
        for (By b : new By[]{late, help, status, query}) Assert.assertNull(baseline(b), "nothing captured before the waits: " + b);

        Assert.assertEquals(waitActions.waitForElementToBeVisible(late, SHORT, 100, false).getText(), "Continue");
        Assert.assertEquals(baseline(late).getTagName(), "button", "visibility wait (after several polls) records the baseline");
        Assert.assertEquals(baseline(late).getText(), "Continue");

        waitActions.waitForElementToBeClickable(help, SHORT, POLL, false);
        Assert.assertEquals(baseline(help).getTagName(), "a", "clickable wait records the baseline");

        waitActions.waitForTextToBePresentInElement(status, "Ready", SHORT, 100, false);
        Assert.assertEquals(baseline(status).getText(), "Ready", "text wait records the element as it is once the text is there");

        waitActions.waitForElementPresence(query, SHORT, POLL, false);
        Assert.assertEquals(baseline(query).getPlaceholder(), "Search", "presence wait records the baseline");
    }

    @Test
    public void aTimedOutWaitRecordsNothing() {
        open("<html><body><button id='hidden' type='button' style='display:none'>Never shown</button></body></html>");
        By hidden = By.id("hidden");
        Assert.assertThrows(TimeoutException.class, () -> waitActions.waitForElementToBeVisible(hidden, 1, 100, false));
        Assert.assertNull(baseline(hidden), "a wait that never succeeded must not record a baseline");
    }

    @Test
    public void mouseTargetsRecordTheirBaselines() {
        open("<html><body><main>"
                + "<div id='menu' style='padding:8px'>Account</div><button id='logout' type='button'>Log out</button>"
                + "<div id='src' draggable='true' style='width:60px;height:30px;background:#ccc'>Card</div>"
                + "<div id='dst' style='width:120px;height:60px;border:1px solid #000'>Done column</div>"
                + "<input id='vol' type='range' min='0' max='10' value='0'><span id='vol-out'>0</span>"
                + "</main></body></html>");
        By menu = By.id("menu"), logout = By.id("logout"), src = By.id("src"), dst = By.id("dst");
        By vol = By.id("vol"), volOut = By.id("vol-out");

        mouseActions.hoverAndClick(menu, logout, SHORT, POLL);
        Assert.assertEquals(baseline(logout).getText(), "Log out", "the click target of hoverAndClick records its baseline");
        Assert.assertNotNull(baseline(menu), "the hovered element keeps being recorded (action path)");

        mouseActions.dragAndDrop(src, dst);
        Assert.assertEquals(baseline(dst).getText(), "Done column", "the drop target records its baseline");

        Assert.assertEquals(mouseActions.moveSliderTo(vol, volOut, 0f), 0f, 0.001f);
        Assert.assertEquals(baseline(vol).getTagName(), "input", "the slider lookup records its baseline");
        Assert.assertEquals(baseline(volOut).getText(), "0", "the value read-out lookup records its baseline");
    }

    @Test
    public void aShadowHitIsStoredUnderItsOwnLocatorAndLeavesLightDomBaselinesUntouched() {
        open("<html><body><main><button id='plain' type='button'>Plain</button><order-card></order-card><script>"
                + "customElements.define('order-card', class extends HTMLElement { constructor(){ super();"
                + " this.attachShadow({mode:'open'}).innerHTML = \"<button class='place' type='button'>Place order</button>\"; } });"
                + "</script></main></body></html>");
        By plain = By.id("plain");
        waitActions.waitForElementToBeVisible(plain, SHORT, POLL, false);
        ElementFingerprint before = baseline(plain);
        Assert.assertNotNull(before);

        By place = By.cssSelector("button.place");   // only reachable through the shadow fallback
        Assert.assertTrue(driver.findElements(place).isEmpty(), "precondition: the document search cannot see the shadow button");
        Assert.assertEquals(waitActions.waitForElementPresence(place, 1, 100, false).getText(), "Place order");

        ElementFingerprint shadow = baseline(place);
        Assert.assertNotNull(shadow, "the shadow fallback hit records a baseline");
        Assert.assertEquals(shadow.getTagName(), "button");
        Assert.assertEquals(shadow.getText(), "Place order");
        Assert.assertTrue(shadow.getIdXPath() != null && !shadow.getIdXPath().isBlank(), "a structural path through the shadow host is recorded");

        ElementFingerprint after = baseline(plain);
        Assert.assertSame(after, before, "the light-DOM locator's baseline is untouched by the shadow capture");
        Assert.assertEquals(after.getText(), "Plain");
    }
}

package Ellithium.core.ai.healing;

import Ellithium.Utilities.interactions.ArenaBaseTest;
import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.openqa.selenium.By;
import org.openqa.selenium.WebElement;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Nesting-level check of an accepted local heal: same-text wrapper / inner node in both directions, and every case where it must not move. */
public class NestingLevelResolverTest extends ArenaBaseTest {

    private static final String MENU = "<ul id='menu'><li id='item'><a id='link' href='#x'>Sign in</a></li><li><a href='#y'>Help</a></li></ul>";

    private void open(String html) {
        driver.switchTo().defaultContent();
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode("<html><body>" + html + "</body></html>", StandardCharsets.UTF_8).replace("+", "%20"));
    }

    private static ElementFingerprint baseline(String json) { return new Gson().fromJson(json, ElementFingerprint.class); }

    private WebElement resolve(String healedId, String action, ElementFingerprint b) {
        return HealingOrchestrator.resolveNestingLevel(driver.findElement(By.id(healedId)), action, b, driver);
    }

    @Test
    public void wrapperMovesToTheInnerElementTheBaselineDescribes() {
        open(MENU);
        WebElement r = resolve("item", "clickOnElement", baseline("{\"tagName\":\"a\",\"text\":\"Sign in\",\"parentTag\":\"li\",\"childIndex\":0}"));
        Assert.assertEquals(r.getAttribute("id"), "link");
    }

    @Test
    public void innerElementMovesToTheWrapperTheBaselineDescribes() {
        open(MENU);
        WebElement r = resolve("link", "findElement", baseline("{\"tagName\":\"li\",\"text\":\"Sign in\",\"parentTag\":\"ul\",\"childIndex\":0}"));
        Assert.assertEquals(r.getAttribute("id"), "item");
    }

    @Test
    public void aDifferentVisibleTextIsAnotherRegionAndNeverMoves() {
        open("<div id='box'><span>Sign in</span><span>Help</span></div>");
        WebElement r = resolve("box", "clickOnElement", baseline("{\"tagName\":\"span\",\"text\":\"Sign in\",\"parentTag\":\"div\",\"childIndex\":0}"));
        Assert.assertEquals(r.getAttribute("id"), "box");
    }

    @Test
    public void textEntryDropdownAndCheckActionsKeepTheirOwnRules() {
        open(MENU);
        ElementFingerprint b = baseline("{\"tagName\":\"a\",\"text\":\"Sign in\",\"parentTag\":\"li\",\"childIndex\":0}");
        for (String action : new String[]{"sendData", "selectDropdownByText", "checkCheckbox", "isElementSelected"}) {
            Assert.assertEquals(resolve("item", action, b).getAttribute("id"), "item", action);
        }
    }

    @Test
    public void twoEquallyGoodAlternativesKeepTheHealedElement() {
        // both wrappers are a div whose parent is a div, first child: equally good -> ambiguous, the healed element stays
        open("<div id='g'><div id='m'><div id='h'><b id='b'>Go</b></div></div></div>");
        WebElement r = resolve("b", "clickOnElement", baseline("{\"tagName\":\"div\",\"text\":\"Go\",\"parentTag\":\"div\",\"childIndex\":0}"));
        Assert.assertEquals(r.getAttribute("id"), "b");
    }

    @Test
    public void aMatchingElementOrNoBaselineIsLeftAlone() {
        open(MENU);
        Assert.assertEquals(resolve("link", "clickOnElement", baseline("{\"tagName\":\"a\",\"text\":\"Sign in\",\"parentTag\":\"li\",\"childIndex\":0}"))
                .getAttribute("id"), "link");
        Assert.assertEquals(resolve("item", "clickOnElement", null).getAttribute("id"), "item");
    }

    @Test
    public void neverMovesOnTheTagAloneWithoutARecordedSlot() {
        // legacy / CSV baselines: no parent tag (childIndex deserialises as 0) -> the slot is unknown and the heal is left as it is
        open(MENU);
        WebElement r = resolve("item", "clickOnElement", baseline("{\"tagName\":\"a\",\"text\":\"Sign in\"}"));
        Assert.assertEquals(r.getAttribute("id"), "item");
    }
}

package Ellithium.core.ai.healing;

import Ellithium.core.ai.locators.LocatorTechniques;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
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

/** The structural CSS path is anchored at body when no stable ancestor exists, so an anonymous page wrapper gets a unique locator. */
public class StructuralPathAnchorChromeTest {
    private ChromeDriver driver;

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage");
        driver = new ChromeDriver(o);
        String html = "<html><body>"
                + "<div class='wrap'><div><p>first</p></div><div><p>second</p></div></div>"
                + "<div class='side'><div><p>third</p></div></div>"
                + "<section id='main'><div><span>scoped</span></div></section>"
                + "<div id='host'></div>"
                + "<script>var h=document.getElementById('host').attachShadow({mode:'open'});"
                + "h.innerHTML='<div><div><b>inner</b></div></div>';</script>"
                + "</body></html>";
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    private String path(Object el) {
        return String.valueOf(((JavascriptExecutor) driver).executeScript(
                LocatorTechniques.STRUCTURAL_PATH_FN + " return __ellPath(arguments[0]);", el));
    }

    private void assertUnique(String css, WebElement target) {
        List<WebElement> hits = driver.findElements(By.cssSelector(css));
        Assert.assertEquals(hits.size(), 1, css + " must be unique");
        Assert.assertEquals(hits.get(0), target, css + " must resolve to the target");
    }

    @Test
    public void anonymousPageWrapperGetsAUniqueBodyAnchoredPath() {
        WebElement wrapper = driver.findElement(By.cssSelector("body > div.wrap"));
        String css = path(wrapper);
        Assert.assertEquals(css, "body > div:nth-of-type(1)");
        assertUnique(css, wrapper);
    }

    @Test
    public void deepAnonymousElementIsAnchoredAndUnique() {
        WebElement second = driver.findElement(By.xpath("//p[text()='second']"));
        String css = path(second);
        Assert.assertTrue(css.startsWith("body > "), css);
        assertUnique(css, second);
    }

    @Test
    public void stableAncestorScopeIsUnchanged() {
        WebElement span = driver.findElement(By.cssSelector("#main span"));
        Assert.assertEquals(path(span), "#main div > span");
    }

    @Test
    public void noBodyAnchorInsideAShadowRootOrOnHtmlAndBody() {
        Object inner = ((JavascriptExecutor) driver).executeScript(
                "return document.getElementById('host').shadowRoot.querySelector('b');");
        Assert.assertFalse(path(inner).startsWith("body"), "a shadow-root element is never anchored at the document body");
        Assert.assertEquals(path(driver.findElement(By.tagName("body"))), "");
        Assert.assertEquals(path(driver.findElement(By.tagName("html"))), "html");
    }

    @Test
    public void tier1UniqueLocatorFallbackResolvesTheWrapper() {
        WebElement wrapper = driver.findElement(By.cssSelector("body > div.wrap"));
        By loc = BaselineStore.ensureUniqueWebLocator(driver, wrapper, By.tagName("div"));
        Assert.assertNotNull(loc, "an anonymous page wrapper must get a unique locator (Tier 1 used to drop its win here)");
        Assert.assertFalse(loc instanceof By.ByTagName, String.valueOf(loc));
        List<WebElement> hits = driver.findElements(loc);
        Assert.assertEquals(hits.size(), 1);
        Assert.assertEquals(hits.get(0), wrapper);
    }
}

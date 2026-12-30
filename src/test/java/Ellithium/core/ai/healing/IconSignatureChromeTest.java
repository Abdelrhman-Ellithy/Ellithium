package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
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

/** Icon signatures in headless Chrome: token normalisation, baseline capture, candidate harvest and the textless re-identification it enables. */
public class IconSignatureChromeTest {
    private WebDriver driver;

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage");
        driver = new ChromeDriver(o);
    }

    @AfterClass(alwaysRun = true)
    public void stop() {
        if (driver != null) driver.quit();
    }

    private void load(String body) {
        String html = "<html><body>" + body + "</body></html>";
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
    }

    private String sig(String id) {
        return (String) ((JavascriptExecutor) driver).executeScript(
                CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS + "return getIconSig(document.getElementById(arguments[0]));", id);
    }

    @Test
    public void tokensFollowGenericIconConventions() {
        load("<button id='s1'><svg><use xlink:href='/assets/sprite.svg#icon-search'></use></svg></button>"
                + "<button id='s2'><svg><use href='#i-close'></use></svg></button>"
                + "<a id='f1' href='/cart'><i class='fa fa-solid fa-lg fa-2x fa-fw fa-shopping-cart'></i></a>"
                + "<span id='f2' class='bi bi-x mdi mdi-menu mdi-24px glyphicon glyphicon-user'></span>"
                + "<a id='m1' href='/'><img src='/static/img/logo.3f9a1c2b.svg?v=2#x'></a>"
                + "<a id='m2' href='/'><img src='https://cdn.example.org/brand_logo-a1b2c3d4.png'></a>"
                + "<button id='p1'><svg viewBox='0 0 24 24'><path d='M10.04 2a8 8 0 1 0 4.9 14.32l5.37 5.37'></path></svg></button>"
                + "<button id='p2'><svg viewBox='0 0 24 24'><path d='M10.01  2 a8,8 0 1 0 4.93 14.3 l5.37 5.37'></path></svg></button>"
                + "<span id='g1' class='icon-button icon-only fa fas material-icons'></span>"
                + "<span id='c1'><i class='ti-home'></i><i class='ri-home-line'></i><i class='la-car'></i><i class='octicon-mark-github'></i>"
                + "<i class='icon-cart'></i><i class='fa-bell'></i><i class='fa-star'></i></span>"
                + "<div id='bar'><button><i class='fa-home'></i></button><button><i class='fa-user'></i></button></div>");
        Assert.assertEquals(sig("s1"), "sprite:search");
        Assert.assertEquals(sig("s2"), "sprite:close");
        Assert.assertEquals(sig("f1"), "iconcls:shopping-cart");
        Assert.assertEquals(sig("f2"), "iconcls:x iconcls:menu iconcls:user");
        Assert.assertEquals(sig("m1"), "img:logo");
        Assert.assertEquals(sig("m2"), "img:brand-logo");
        Assert.assertTrue(sig("p1").matches("svgpath:[0-9a-f]{8}"), sig("p1"));
        Assert.assertEquals(sig("p2"), sig("p1"), "numbers rounded to 1 decimal, separators collapsed");
        Assert.assertNull(sig("g1"), "bare library, style and generic tokens carry no identity");
        Assert.assertEquals(sig("c1").split(" ").length, 6, "capped at 6 tokens: " + sig("c1"));
        Assert.assertNull(sig("bar"), "a container of several controls is not one icon");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void textlessButtonWithChangedIdAndClassIsRecoveredByItsSprite() {
        String sprites = "<svg style='display:none'><symbol id='icon-search'><path d='M1 1h5'/></symbol><symbol id='icon-menu'><path d='M2 2h6'/></symbol></svg>";
        load(sprites + "<header><button id='btn-search' class='hdr-btn-a'><svg><use href='#icon-search'/></svg></button>"
                + "<button id='btn-menu' class='hdr-btn-b'><svg><use href='#icon-menu'/></svg></button></header>");
        ElementFingerprint base = ElementFingerprint.capture(driver, By.id("btn-search"), driver.findElement(By.id("btn-search")));
        Assert.assertEquals(base.getIconSig(), "sprite:search");
        Assert.assertNull(base.getText());

        // next release: both ids and classes rewritten, menu now first; nothing but the icon identifies the search button
        load(sprites + "<header><button id='x91' class='nav-c1'><svg><use href='#icon-menu'/></svg></button>"
                + "<button id='x92' class='nav-c1'><svg><use href='#icon-search'/></svg></button></header>");
        List<Map<String, Object>> pool = CandidateAttributeBatcher.harvestCandidates(driver, "CLICK", 50);
        Map<String, Object> search = null, menu = null;
        for (Map<String, Object> m : pool) {
            if ("x92".equals(m.get("id"))) search = m;
            if ("x91".equals(m.get("id"))) menu = m;
        }
        Assert.assertNotNull(search, "harvest: " + pool);
        Assert.assertNotNull(menu, "harvest: " + pool);
        Assert.assertEquals(search.get("icon-sig"), "sprite:search");
        Assert.assertEquals(menu.get("icon-sig"), "sprite:menu");

        EnsembleHealer.FusionTerms ts = terms(base, search), tm = terms(base, menu);
        Assert.assertEquals(ts.rareBonus(), 0.06, 1e-12);
        Assert.assertEquals(tm.rareBonus(), 0.0, "a different icon is never penalised, just not credited");
        Assert.assertTrue(ts.coreFused() > tm.coreFused(), ts + " vs " + tm);

        // legacy baseline (no signature) scores both candidates exactly as before
        base.setIconSig(null);
        Assert.assertEquals(terms(base, search).rareBonus(), terms(base, menu).rareBonus());
    }

    private static EnsembleHealer.FusionTerms terms(ElementFingerprint b, Map<String, Object> a) {
        double s1 = b.scoreSimilarityDetailed(a, null).clampedScore();
        return EnsembleHealer.fusionTerms(b, a, 0.60, s1, Double.NaN, 0.5, false, true, () -> false);
    }
}

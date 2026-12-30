package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A container baseline whose element lost its id is admitted back into the warm pool; interactive baselines are untouched. */
public class ContainerSupplementChromeTest {
    private ChromeDriver driver;
    private static final String LONG = "Lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor incididunt ut labore et dolore "
            + "magna aliqua ut enim ad minim veniam quis nostrud exercitation ullamco laboris nisi ut aliquip ex ea commodo";

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage");
        driver = new ChromeDriver(o);
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    private void load(String body) {
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode("<html><body>" + body + "</body></html>", StandardCharsets.UTF_8).replace("+", "%20"));
    }

    private static String page(boolean withId, int fillers) {
        StringBuilder sb = new StringBuilder("<header><a href='/'>Home</a></header><main>");
        for (int i = 0; i < fillers; i++) sb.append("<div><p>").append(LONG).append(" filler ").append(i).append("</p></div>");
        sb.append("<div").append(withId ? " id='promo-panel'" : "").append(" class='promo panel'><h3>Spring offer</h3><p>").append(LONG)
          .append(" spring offer details</p><a href='/buy'>Buy</a></div>");
        sb.append("</main><footer><button type='button'>Subscribe</button></footer>");
        return sb.toString();
    }

    private Set<Object> poolIndices(List<Map<String, Object>> c) {
        Set<Object> s = new HashSet<>();
        for (Map<String, Object> m : c) s.add(((Number) m.get("_poolIdx")).intValue());
        return s;
    }

    private Integer indexOf(List<Map<String, Object>> cands, WebElement target) {
        for (Map<String, Object> m : cands) {
            int idx = ((Number) m.get("_poolIdx")).intValue();
            if (target.equals(CandidateAttributeBatcher.getFromPool(driver, idx))) return idx;
        }
        return null;
    }

    @Test
    public void strippedIdContainerIsAdmittedAndRankedFirstAmongSupplements() {
        load(page(true, 3));
        WebElement old = driver.findElement(By.id("promo-panel"));
        ElementFingerprint baseline = ElementFingerprint.capture(driver, By.cssSelector("x-never"), old);
        load(page(false, 3));
        WebElement target = driver.findElement(By.cssSelector("div.promo"));
        List<Map<String, Object>> harvested = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        Assert.assertNull(indexOf(harvested, target), "precondition: the harvester skips an identity-less text-heavy div");
        Assert.assertTrue(ContainerSupplement.applies(baseline));
        List<Map<String, Object>> ext = ContainerSupplement.extend(driver, baseline, harvested);
        Assert.assertEquals(ext.subList(0, harvested.size()), harvested, "harvested candidates are kept as they were, in order");
        Integer ti = indexOf(ext, target);
        Assert.assertNotNull(ti, "the container joins the pool");
        Map<String, Object> first = ext.get(harvested.size());
        Assert.assertEquals(((Number) first.get("_poolIdx")).intValue(), ti.intValue(), "the structurally closest container comes first");
        Assert.assertEquals(first.get("tag"), "div");
        for (String k : new String[]{"text", "idxpath", "landmark", "attr-bag", "visible", "parent-tag", "child-index"})
            Assert.assertTrue(first.containsKey(k), "harvester key " + k);
        Assert.assertEquals(poolIndices(ext).size(), ext.size(), "no element appears twice");
    }

    @Test
    public void admissionIsBoundedAndNeverRepeatsHarvestedElements() {
        load(page(true, 0));
        ElementFingerprint baseline = ElementFingerprint.capture(driver, By.cssSelector("x-never"), driver.findElement(By.id("promo-panel")));
        load(page(false, 60));
        List<Map<String, Object>> harvested = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        List<Map<String, Object>> ext = ContainerSupplement.extend(driver, baseline, harvested);
        Assert.assertTrue(ext.size() - harvested.size() <= ContainerSupplement.MAX, "at most MAX containers are added");
        Assert.assertTrue(ext.size() > harvested.size(), "same-tag containers exist and are admitted");
        Object count = ((JavascriptExecutor) driver).executeScript(
                "var p=window.__ellithiumPool,s=new Set(p);return s.size===p.length;");
        Assert.assertEquals(count, Boolean.TRUE, "the pool holds each element once");
    }

    @Test
    public void interactiveBaselineAndColdStartAreUntouched() {
        load(page(true, 2));
        ElementFingerprint button = ElementFingerprint.capture(driver, By.cssSelector("x-never"), driver.findElement(By.tagName("button")));
        Assert.assertFalse(ContainerSupplement.applies(button));
        List<Map<String, Object>> harvested = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        Assert.assertSame(ContainerSupplement.extend(driver, button, harvested), harvested);
        Assert.assertSame(ContainerSupplement.extend(driver, null, harvested), harvested);
        Assert.assertFalse(ContainerSupplement.applies(null));
    }
}

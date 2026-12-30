package Ellithium.core.ai.dom;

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

/** A narrow harvest that finds nothing falls back to ANY inside the same script, with the same result as an ANY harvest. */
public class HarvestFallbackChromeTest {
    private ChromeDriver driver;

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage");
        driver = new ChromeDriver(o);
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    private static String key(Map<String, Object> m) {
        return m.get("tag") + "|" + m.get("text") + "|" + m.get("href");
    }

    @Test
    public void emptyNarrowHarvestEqualsAnyHarvest() {
        String html = "<html><body><main><h2>Docs</h2><a href='/a'>Alpha</a> <a href='/b'>Beta</a>"
                + "<button type='button'>Gamma</button><p>Text</p></main></body></html>";
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
        List<Map<String, Object>> any = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 50);
        List<Map<String, Object>> type = CandidateAttributeBatcher.harvestCandidates(driver, "TYPE", 50);   // no editable control
        Assert.assertFalse(any.isEmpty(), "the page has candidates");
        Assert.assertEquals(type.stream().map(HarvestFallbackChromeTest::key).toList(), any.stream().map(HarvestFallbackChromeTest::key).toList(),
                "an empty narrow harvest returns the ANY harvest");
        List<Map<String, Object>> click = CandidateAttributeBatcher.harvestCandidates(driver, "CLICK", 50);
        Assert.assertFalse(click.isEmpty(), "a non-empty narrow harvest is returned as is");
    }
}

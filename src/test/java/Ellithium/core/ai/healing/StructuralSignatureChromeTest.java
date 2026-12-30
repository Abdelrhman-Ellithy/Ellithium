package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.dom.InteractiveElements;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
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
import java.util.Map;

/** The harvested / captured structural signature on a real DOM, aria-labelledby bridging and the selection-query guard. */
public class StructuralSignatureChromeTest {
    private ChromeDriver driver;

    private static final String PAGE = "<header><nav><a id='h-contact' href='/c'>Contact</a></nav></header>"
            + "<main><h2>Plans</h2><div id='card' class='card' onclick='1'><span>Pro plan</span><a id='buy' href='/buy'>Buy now</a></div>"
            + "<span id='mail-lbl'>Email address</span><input id='mail' aria-labelledby='mail-lbl'>"
            + "<label for='nm'>Full name</label><input id='nm'>"
            + "<div id='chk-wrap' class='opt'><input id='chk' type='checkbox'> Remember me</div>"
            + "<div id='plain'>Just text</div></main>"
            + "<footer><a id='f-contact' href='/c'>Contact</a></footer>";

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1280,900");
        driver = new ChromeDriver(o);
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode("<html><body>" + PAGE + "</body></html>", StandardCharsets.UTF_8).replace("+", "%20"));
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> harvestedStruct(String id) {
        List<Map<String, Object>> c = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        for (Map<String, Object> m : c) if (id.equals(m.get("id"))) return (Map<String, Object>) m.get("struct");
        throw new AssertionError("not harvested: " + id);
    }

    @Test
    public void harvestCarriesOwnTextShapeSkeletonLabelAndRatiosOnly() {
        Map<String, Object> card = harvestedStruct("card"), buy = harvestedStruct("buy");
        Assert.assertEquals(card.get("own"), "", "the card's text comes from its children only");
        Assert.assertEquals(buy.get("own"), "Buy now");
        Assert.assertEquals(((Number) card.get("cc")).intValue(), 2);
        Assert.assertEquals(((Number) card.get("ia")).intValue(), 1, "one interactive descendant (the link)");
        Assert.assertEquals(((Number) buy.get("dep")).intValue(), ((Number) card.get("dep")).intValue() + 1);
        Assert.assertEquals(buy.get("sk"), "span,a");
        for (String k : new String[]{"gx", "gy", "gw", "gh"}) {
            double v = ((Number) buy.get(k)).doubleValue();
            Assert.assertTrue(v >= 0 && v <= 1.5, k + " is a ratio, not pixels: " + v);
        }
        Assert.assertEquals(harvestedStruct("mail").get("lbl"), "Email address", "aria-labelledby text");
        Assert.assertEquals(harvestedStruct("nm").get("lbl"), "Full name", "label[for] text");
        Map<String, Object> hc = harvestedStruct("h-contact");
        Assert.assertNotNull(hc.get("ly"), "landmark-relative offset inside <header>");
    }

    @Test
    public void baselineCaptureCarriesTheSameSignature() {
        WebElement buy = driver.findElement(By.id("buy"));
        ElementFingerprint fp = ElementFingerprint.capture(driver, By.cssSelector("x-never"), buy);
        Map<String, Object> s = StructuralTerms.baselineStruct(fp);
        Assert.assertNotNull(s);
        Assert.assertEquals(s.get("own"), "Buy now");
        Assert.assertEquals(s.get("sk"), "span,a");
        double[] self = StructuralTerms.row(fp, Map.of("struct", harvestedStruct("buy"), "landmark", "main"));
        Assert.assertEquals(self[0], 1.0, 1e-12, "own_sim with itself");
        Assert.assertEquals(self[6], 1.0, 1e-12, "skel_sim with itself");
        Assert.assertEquals(self[8], 0.0, 1e-9, "gy_d with itself");
    }

    @Test
    public void ariaLabelledByBridgesLabelTextToItsControl() {
        WebElement lbl = driver.findElement(By.id("mail-lbl"));
        WebElement out = InteractiveElements.bridgeLabelControl(lbl, "sendData", driver);
        Assert.assertEquals(out.getAttribute("id"), "mail");
        Assert.assertEquals(InteractiveElements.bridgeLabelControl(lbl, "clickOnElement", driver).getAttribute("id"), "mail-lbl",
                "clicks keep the healed element");
        WebElement plain = driver.findElement(By.id("plain"));
        Assert.assertEquals(InteractiveElements.bridgeLabelControl(plain, "sendData", driver).getAttribute("id"), "plain",
                "an element no control references is kept");
    }

    @Test
    public void selectionQueryNeedsASelectableControl() {
        Assert.assertEquals(HealingOrchestrator.resolveSelectableControl(driver.findElement(By.id("chk")), "T", driver).getAttribute("id"), "chk");
        Assert.assertEquals(HealingOrchestrator.resolveSelectableControl(driver.findElement(By.id("chk-wrap")), "T", driver).getAttribute("id"), "chk",
                "a wrapper resolves to its single checkbox");
        Assert.assertNull(HealingOrchestrator.resolveSelectableControl(driver.findElement(By.id("plain")), "T", driver),
                "a plain text container has no selection state");
    }
}

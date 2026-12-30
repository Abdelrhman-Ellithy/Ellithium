package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.fusion.FusionDecision;
import Ellithium.core.ai.models.ElementFingerprint;
import org.openqa.selenium.By;
import org.openqa.selenium.Dimension;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Responsive reflow between capture and heal: the baseline is captured at a wide desktop width, the page is healed after resizing to a phone
 * width (nav and cards stack). The size-normalised geometry moves, and the tree ranker / tree gate must still pick the original element, also
 * against a same-text twin in the footer.
 */
public class TreeFusionReflowChromeTest {
    private ChromeDriver driver;

    private static final String PAGE = "<style>body{margin:0;font:16px sans-serif} header nav{display:flex;gap:24px;padding:12px}"
            + " main .grid{display:grid;grid-template-columns:repeat(3,1fr);gap:16px;padding:16px} .card{border:1px solid #ccc;padding:12px;height:180px}"
            + " footer{padding:24px;background:#eee} footer a{margin-right:16px}"
            + " @media (max-width:800px){header nav{flex-direction:column;gap:6px} main .grid{grid-template-columns:1fr}}</style>"
            + "<header><nav><a href='/'>Home</a><a href='/pricing'>Pricing</a><a href='/docs'>Docs</a><a href='/contact'>Contact</a></nav></header>"
            + "<main><h2>Plans</h2><div class='grid'>"
            + "<div class='card'><h3>Starter</h3><a href='/buy/starter'>Choose plan</a></div>"
            + "<div class='card'><h3>Team</h3><a href='/buy/team'>Choose plan</a></div>"
            + "<div class='card'><h3>Scale</h3><a href='/buy/scale'>Choose plan</a></div></div></main>"
            + "<footer><a href='/about'>About</a><a href='/contact'>Contact</a><a href='/legal'>Legal</a>" + filler() + "</footer>";

    /** Enough footer links that the shortlist reaches the tree gate's minimum pool, so the gate itself is exercised under reflow. */
    private static String filler() {
        StringBuilder sb = new StringBuilder("<ul class='sitemap'>");
        for (int i = 1; i <= 24; i++) sb.append("<li><a href='/topic/").append(i).append("'>Topic ").append(i).append("</a></li>");
        return sb.append("</ul>").toString();
    }

    @BeforeClass
    public void start() {
        ChromeOptions o = new ChromeOptions();
        o.addArguments("--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1440,900");
        driver = new ChromeDriver(o);
        TreeFusion.reset();
    }

    @AfterClass(alwaysRun = true)
    public void stop() { if (driver != null) driver.quit(); }

    private void load(int width, int height) {
        driver.manage().window().setSize(new Dimension(width, height));
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode("<html><body>" + PAGE + "</body></html>", StandardCharsets.UTF_8).replace("+", "%20"));
    }

    private int healAfterReflow(By targetAtCapture) {
        load(1440, 900);
        WebElement target = driver.findElement(targetAtCapture);
        ElementFingerprint baseline = ElementFingerprint.capture(driver, By.cssSelector("x-never"), target);
        Assert.assertTrue(TreeFusion.appliesTo(baseline), "a freshly captured baseline carries the structural signature: " + TreeFusion.lastError());
        double wideX = ((Number) StructuralTerms.baselineStruct(baseline).get("gw")).doubleValue();

        load(390, 844);   // phone width: the nav stacks vertically, the card grid becomes one column
        WebElement expected = driver.findElement(targetAtCapture);
        List<Map<String, Object>> harvested = CandidateAttributeBatcher.harvestCandidates(driver, "ANY", 1200);
        List<FusionDecision.Cand> pool = new ArrayList<>();
        int expectIdx = -1;
        for (Map<String, Object> m : harvested) {
            int idx = ((Number) m.get("_poolIdx")).intValue();
            if (!"a".equals(m.get("tag"))) continue;
            if (expected.equals(CandidateAttributeBatcher.getFromPool(driver, idx))) expectIdx = pool.size();
            pool.add(new FusionDecision.Cand(idx, m, 0.80));   // equal cosines: the structural / similarity terms must decide
            @SuppressWarnings("unchecked") Map<String, Object> st = (Map<String, Object>) m.get("struct");
            if (expected.equals(CandidateAttributeBatcher.getFromPool(driver, idx)))
                Assert.assertNotEquals(((Number) st.get("gw")).doubleValue(), wideX, 1e-6, "the reflow really changed the normalised geometry");
        }
        Assert.assertTrue(expectIdx >= 0, "the original element is harvested after the resize");
        FusionDecision.Result r = TreeFusion.decide(baseline, pool);
        Assert.assertNotNull(r);
        Assert.assertTrue(pool.size() >= TreeFusion.minPool(), "the shortlist reaches the gate's domain: " + pool.size());
        TreeFusion.Gated g = TreeFusion.gated(baseline, pool);
        Assert.assertNotNull(g);
        Assert.assertEquals(g.index(), r.index(), "gate and ranker agree on the winner");
        Assert.assertTrue(g.pValid() >= 0 && g.pValid() <= 1 && !Double.isNaN(g.pValid()));
        Assert.assertEquals(r.index(), expectIdx, "the ranked winner after reflow is the original element");
        return r.index();
    }

    @Test
    public void headerLinkSurvivesPhoneReflow() {
        healAfterReflow(By.cssSelector("header a[href='/pricing']"));
    }

    @Test
    public void headerContactBeatsItsFooterTwinAfterReflow() {
        healAfterReflow(By.cssSelector("header a[href='/contact']"));
    }
}

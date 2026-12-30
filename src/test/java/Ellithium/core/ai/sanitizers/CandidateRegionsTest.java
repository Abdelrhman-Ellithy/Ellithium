package Ellithium.core.ai.sanitizers;

import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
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

/** The candidate-region extractor in headless Chrome: card containers, shared containers merged, heading + landmark, live page untouched. */
public class CandidateRegionsTest {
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

    @Test
    @SuppressWarnings("unchecked")
    public void regionsAreCardsWithHeadingLandmarkAndMarkedCandidates() {
        StringBuilder html = new StringBuilder("<html><body><header><nav aria-label=\"Primary\"><a href=\"/\">Home</a></nav></header><main>"
                + "<h2>Plans</h2><ul>");
        html.append("<li class=\"card\"><b>Teams</b> <span>for groups</span> <a id=\"a1\" href=\"/teams\">Learn more</a> "
                + "<a id=\"a2\" href=\"/teams/buy\">Buy now</a></li>");
        html.append("<li class=\"card\"><b>Students</b> <span>for schools</span> <a id=\"a3\" href=\"/edu\">Learn more</a></li>");
        html.append("</ul></main></body></html>");
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html.toString(), StandardCharsets.UTF_8).replace("+", "%20"));
        WebElement a1 = driver.findElement(By.id("a1")), a2 = driver.findElement(By.id("a2")), a3 = driver.findElement(By.id("a3"));
        String before = (String) ((JavascriptExecutor) driver).executeScript("return document.documentElement.outerHTML;");
        List<Map<String, Object>> out = (List<Map<String, Object>>) ((JavascriptExecutor) driver)
                .executeScript(CandidateRegions.JS, java.util.Arrays.asList(a1, null, a3, a2));
        String after = (String) ((JavascriptExecutor) driver).executeScript("return document.documentElement.outerHTML;");
        Assert.assertEquals(after, before, "the live page is never modified");
        Assert.assertEquals(out.size(), 2, "a1 and a2 share their card: " + out);
        Map<String, Object> teams = out.get(0), students = out.get(1);
        Assert.assertEquals(teams.get("labels").toString(), "[1, 4]");
        Assert.assertEquals(students.get("labels").toString(), "[3]");
        String th = teams.get("html").toString();
        Assert.assertTrue(th.startsWith("<li") && th.contains("Teams") && th.contains("data-ell-candidate=\"1\"") && th.contains("data-ell-candidate=\"4\""), th);
        Assert.assertFalse(th.contains("Students"), "one card per region: " + th);
        Assert.assertEquals(teams.get("heading"), "Plans");
        Assert.assertEquals(teams.get("landmark"), "main");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aPageWrapperCandidateIsSummarisedAndNeverSwallowsOtherRegions() {
        StringBuilder html = new StringBuilder("<html><body><div id=\"wrap\"><header><a id=\"logo\" href=\"/\">Logo</a> <a id=\"in\" href=\"/login\">Sign in</a></header>");
        for (int i = 0; i < 80; i++) html.append("<p>paragraph ").append(i).append(" with some filler text</p>");
        html.append("<footer><a id=\"help\" href=\"/help\">Help</a></footer></div></body></html>");
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html.toString(), StandardCharsets.UTF_8).replace("+", "%20"));
        WebElement wrap = driver.findElement(By.id("wrap")), logo = driver.findElement(By.id("logo")), help = driver.findElement(By.id("help"));
        List<Map<String, Object>> out = (List<Map<String, Object>>) ((JavascriptExecutor) driver)
                .executeScript(CandidateRegions.JS, java.util.Arrays.asList(logo, wrap, help));
        Assert.assertEquals(out.size(), 3, "the wrapper keeps its own summary region: " + out);
        Assert.assertEquals(out.get(0).get("labels").toString(), "[1]");
        Assert.assertEquals(out.get(1).get("labels").toString(), "[2]");
        String wrapHtml = out.get(1).get("html").toString();
        Assert.assertTrue(wrapHtml.startsWith("<div id=\"wrap\"") && wrapHtml.contains("data-ell-candidate=\"2\"") && wrapHtml.length() < 400,
                "shallow summary: " + wrapHtml);
        Assert.assertTrue(out.get(2).get("html").toString().contains("Help"));
    }
}

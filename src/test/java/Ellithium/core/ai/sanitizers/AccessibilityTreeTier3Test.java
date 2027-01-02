package Ellithium.core.ai.sanitizers;

import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Tier-3 accessibility tree: pure-JavaScript pruning (headless Chrome, no DevTools protocol) and the Appium native-context fallback. */
public class AccessibilityTreeTier3Test {
    private ChromeDriver driver;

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
    public void javascriptTreePrunesHiddenAndInertAndKeepsNamesAndStates() throws Exception {
        String html = "<html><head><title>Shop</title></head><body>"
                + "<nav aria-label='Primary'><a href='/home' aria-current='page'>Home</a></nav>"
                + "<main><h1>Checkout</h1>"
                + "<label>Email address <input id='em' type='email'></label>"
                + "<button aria-expanded='false' aria-controls='m'>Menu</button>"
                + "<button style='display:none'>GhostDisplay</button>"
                + "<div aria-hidden='true'><button>GhostAria</button></div>"
                + "<div inert><button>GhostInert</button></div>"
                + "<span id='lbl'>Promo code</span><input aria-labelledby='lbl'>"
                + "</main></body></html>";
        driver.get("data:text/html;charset=utf-8," + URLEncoder.encode(html, StandardCharsets.UTF_8).replace("+", "%20"));
        String full = AccessibilityTreeExtractor.extractForTier3(driver, null, 8000);
        // the header echoes the page URL, and a data: URL contains the test HTML itself, so assertions read the tree body only
        String tree = full.substring(full.indexOf("[navigation"));
        Assert.assertTrue(tree.contains("[navigation \"Primary\"]"), tree);
        // states use the shared accessibility module's vocabulary (BrowserScripts.AX_CORE_JS: current, expanded / collapsed)
        Assert.assertTrue(tree.contains("link \"Home\" href=\"/home\" current"), tree);
        Assert.assertTrue(tree.contains("heading \"Checkout\""), tree);
        Assert.assertTrue(tree.contains("textbox \"Email address\""), "implicit <label> name: " + tree);
        Assert.assertTrue(tree.contains("button \"Menu\" collapsed"), tree);
        Assert.assertTrue(tree.contains("textbox \"Promo code\""), "aria-labelledby name: " + tree);
        Assert.assertFalse(tree.contains("GhostDisplay"), "display:none pruned: " + tree);
        Assert.assertFalse(tree.contains("GhostAria"), "aria-hidden subtree pruned");
        Assert.assertFalse(tree.contains("GhostInert"), "inert subtree pruned");
        Assert.assertTrue(AccessibilityTreeExtractor.extractForTier3(driver, null, 600).length() <= 600, "cap honoured");
        Assert.assertTrue(full.contains("URL: inline-document") && !full.contains("data:text/html"), "inline document URL never sent: " + full);
        int maxIndent = 0;
        for (String line : tree.split("\n")) maxIndent = Math.max(maxIndent, line.length() - line.stripLeading().length());
        Assert.assertTrue(maxIndent <= 16, "indentation follows kept depth (max " + maxIndent + " spaces)");
    }

    @Test
    public void browsersAndGridDriversAreNeverTreatedAsNative() {
        Assert.assertFalse(AccessibilityTreeExtractor.isNativeAppContext(driver));
        Assert.assertFalse(AccessibilityTreeExtractor.isNativeAppContext(new Object()));
    }

    /** Minimal stand-ins for an Appium driver's context switching (public getContext()). */
    public static final class NativeStub { public String getContext() { return "NATIVE_APP"; } }
    public static final class WebViewStub { public String getContext() { return "WEBVIEW_com.example"; } }

    @Test
    public void appiumContextDetection() {
        Assert.assertTrue(AccessibilityTreeExtractor.isNativeAppContext(new NativeStub()));
        Assert.assertFalse(AccessibilityTreeExtractor.isNativeAppContext(new WebViewStub()), "a WebView context uses the JavaScript tree");
    }

    @Test
    public void nativeHierarchyIsPrunedToAccessibleNodes() {
        String android = "<?xml version='1.0' encoding='UTF-8'?><hierarchy rotation='0'>"
                + "<android.widget.FrameLayout displayed='true'>"
                + "<android.widget.TextView text='Sign in' resource-id='com.app:id/title' displayed='true'/>"
                + "<android.widget.EditText text='' content-desc='Email' resource-id='com.app:id/email' clickable='true' displayed='true'/>"
                + "<android.widget.Button text='Continue' clickable='true' enabled='false' displayed='true'/>"
                + "<android.widget.Button text='Hidden' displayed='false'/>"
                + "<android.view.View displayed='true'/>"
                + "</android.widget.FrameLayout></hierarchy>";
        Assert.assertTrue(AccessibilityTreeExtractor.looksLikeNativeHierarchy(android));
        String t = AccessibilityTreeExtractor.nativeTree(android, 8000);
        Assert.assertTrue(t.contains("TextView \"Sign in\" id=com.app:id/title"), t);
        Assert.assertTrue(t.contains("EditText \"Email\" id=com.app:id/email clickable"), t);
        Assert.assertTrue(t.contains("Button \"Continue\" clickable disabled"), t);
        Assert.assertFalse(t.contains("Hidden"), "invisible nodes pruned");
        Assert.assertFalse(t.contains("View\n") || t.trim().endsWith("View"), "anonymous containers pruned");
        String ios = "<AppiumAUT><XCUIElementTypeApplication name='Shop'><XCUIElementTypeButton name='Pay' label='Pay now' visible='true'/>"
                + "<XCUIElementTypeSecureTextField name='password' visible='true'/></XCUIElementTypeApplication></AppiumAUT>";
        String ti = AccessibilityTreeExtractor.nativeTree(ios, 8000);
        Assert.assertTrue(ti.contains("XCUIElementTypeButton \"Pay now\" clickable"), ti);
        Assert.assertTrue(ti.contains("XCUIElementTypeSecureTextField \"password\" clickable"), ti);
        Assert.assertEquals(AccessibilityTreeExtractor.nativeTree("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><hierarchy>&e;</hierarchy>", 8000), "",
                "DTDs / external entities are refused");
        Assert.assertTrue(AccessibilityTreeExtractor.nativeTree(android, 512).length() <= 512);
    }

    /** Java refuses XML with more than 100 levels by default. */
    @Test
    public void aDeepNativeScreenKeepsItsElements() {
        for (int levels : new int[]{99, 100, 101, 400, 998}) {
            String box = "<node class=\"android.view.ViewGroup\">";
            String button = "<node class=\"android.widget.Button\" text=\"Pay now\" clickable=\"true\"/>";
            String screen = "<hierarchy>" + box.repeat(levels - 2) + button + "</node>".repeat(levels - 2) + "</hierarchy>";
            Assert.assertEquals(AccessibilityTreeExtractor.nativeTree(screen, 8000).trim(), "Button \"Pay now\" clickable", levels + " levels");
        }
    }
}

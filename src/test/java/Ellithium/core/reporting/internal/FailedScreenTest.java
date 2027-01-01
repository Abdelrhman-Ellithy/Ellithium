package Ellithium.core.reporting.internal;

import Ellithium.core.driver.DriverConfiguration;
import Ellithium.core.driver.DriverType;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.driver.LocalDriverType;
import Ellithium.core.driver.MobileDriverType;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.appium.java_client.android.AndroidDriver;
import org.openqa.selenium.MutableCapabilities;
import org.openqa.selenium.NoSuchSessionException;
import org.openqa.selenium.WebDriver;
import org.testng.annotations.Test;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;

public class FailedScreenTest {

    private static final String DECLARATION = "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n";
    private static final int ENOUGH = 1_000_000;

    private static String screen(String... elements) {
        return DECLARATION + "<hierarchy index=\"0\" class=\"hierarchy\" rotation=\"0\" width=\"1080\" height=\"2340\">\n"
                + String.join("\n", elements) + "\n</hierarchy>";
    }

    private static String field(String id, String text, String more) {
        return "<android.widget.EditText class=\"android.widget.EditText\" resource-id=\"" + id + "\" text=\"" + text + "\" " + more
                + " bounds=\"[0,1234][1080,2340]\"/>";
    }

    private static String kept(String... elements) throws Exception {
        FailedScreen.Tree tree = FailedScreen.withoutSecrets(screen(elements), ENOUGH);
        assertTrue(tree.complete());
        return tree.xml();
    }

    private static Element parse(String xml) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
    }

    @Test
    public void idsTextsAndStatesStayAsTheyAre() throws Exception {
        String text = "\u0645\u0631\u062D\u0628\u0627 \uD83D\uDED2 \"5 < 6\" & 'x'\nsecond\tline";
        String xml = kept("<android.view.ViewGroup class=\"android.view.ViewGroup\" package=\"com.shop.password\" "
                + "resource-id=\"com.shop.password:id/login\" bounds=\"[0,80][1080,250]\">"
                + "<android.widget.Button text=\"\u0645\u0631\u062D\u0628\u0627 \uD83D\uDED2 &quot;5 &lt; 6&quot; &amp; 'x'&#10;second&#9;line\" "
                + "content-desc=\"Forgot password?\" enabled=\"false\"/></android.view.ViewGroup>");
        Element root = parse(xml);
        Element group = (Element) root.getElementsByTagName("android.view.ViewGroup").item(0);
        Element button = (Element) group.getElementsByTagName("android.widget.Button").item(0);
        assertEquals(group.getAttribute("resource-id"), "com.shop.password:id/login", "a package can be called password");
        assertEquals(group.getAttribute("bounds"), "[0,80][1080,250]");
        assertEquals(button.getAttribute("text"), text);
        assertEquals(button.getAttribute("content-desc"), "Forgot password?");
        assertEquals(button.getAttribute("enabled"), "false");
        assertEquals(root.getAttribute("width"), "1080");
    }

    @Test
    public void whatSomebodyTypedIntoASecretFieldIsHidden() throws Exception {
        for (String field : List.of(
                field("com.shop:id/field1", "Hunter2!", "password=\"true\""),
                field("com.shop:id/et_password", "Hunter2!", "password=\"false\""), // shown with the eye button
                field("com.shop:id/field1", "Hunter2!", "password=\"false\" hint=\"Enter your password\""),
                field("com.shop:id/field1", "Hunter2!", "password=\"false\" content-desc=\"One-time token\""),
                field("com.shop:id/otp", "Hunter2!", ""),
                "<XCUIElementTypeSecureTextField type=\"XCUIElementTypeSecureTextField\" name=\"field1\" value=\"Hunter2!\" label=\"\"/>",
                "<XCUIElementTypeTextField name=\"cardNumber\" value=\"Hunter2!\"/>",
                "<android.widget.TextView resource-id=\"com.shop:id/access_token\" text=\"Hunter2!\"/>")) {
            // The row around the field repeats its text, as some frameworks do for screen readers.
            String xml = kept("<android.view.View content-desc=\"Login, Hunter2!\">" + field + "</android.view.View>");
            assertFalse(xml.contains("Hunter2"), xml);
            assertTrue(xml.contains("\"Login, " + SecretMask.MASK + "\""), xml);
        }
        assertFalse(kept("<android.widget.TextView text=\"Authorization: Bearer abcdefgh12345\"/>").contains("abcdefgh12345"));
        assertFalse(kept("<android.widget.TextView content-desc=\"https://example.com/?token=abc1\"/>").contains("abc1"));
    }

    @Test
    public void aSecretOfDigitsDoesNotDamageTheRest() throws Exception {
        String xml = kept(field("com.shop:id/pin", "1234", "password=\"true\""),
                "<android.widget.Button text=\"1\" resource-id=\"com.shop:id/pin_1234\"/>");
        assertEquals(xml.split("\\[0,1234]").length, 2, "the place on the screen is no secret: " + xml);
        assertTrue(xml.contains("com.shop:id/pin_1234") && xml.contains("text=\"1\""), xml);
        assertFalse(xml.contains("\"1234\""), xml);
    }

    @Test
    public void wordsAboutASecretAreNotHidden() throws Exception {
        for (String element : List.of(
                field("com.shop:id/password", "Password", "password=\"true\" hint=\"Password\""),
                field("com.shop:id/password", "Passwort", "password=\"true\" showing-hint=\"true\""),
                field("com.shop:id/search", "blue shoes", "password=\"false\""),
                "<android.widget.TextView resource-id=\"com.shop:id/password_label\" text=\"Password\"/>",
                "<android.widget.TextView resource-id=\"com.shop:id/password_rules\" text=\"At least 8 characters\"/>")) {
            assertFalse(kept(element).contains(SecretMask.MASK), element);
        }
    }

    @Test
    public void onlyTheTreeOfAnAppIsKept() throws Exception {
        assertNull(FailedScreen.withoutSecrets(null, ENOUGH));
        assertNull(FailedScreen.withoutSecrets("  ", ENOUGH));
        assertNull(FailedScreen.withoutSecrets("<html><body><input type=\"hidden\" value=\"x\"/></body></html>", ENOUGH));
        assertNull(FailedScreen.withoutSecrets("<html lang=\"en\"><body><br><p>open", ENOUGH), "nobody has to read the rest");
        assertEquals(FailedScreen.withoutSecrets("<AppiumAUT><XCUIElementTypeApplication name=\"Shop\"/></AppiumAUT>", ENOUGH).xml(),
                "<AppiumAUT>\n <XCUIElementTypeApplication name=\"Shop\"/>\n</AppiumAUT>\n");
        assertEquals(kept("<!-- a --><android.view.View/>text").lines().count(), 3, "only elements");
        for (String broken : List.of("<hierarchy><android.view.View", "<hierarchy></b></hierarchy>", "no tree",
                "<!DOCTYPE hierarchy [<!ENTITY file SYSTEM \"file:///etc/passwd\">]><hierarchy text=\"&file;\"/>")) {
            assertThrows(Exception.class, () -> FailedScreen.withoutSecrets(broken, ENOUGH));
        }
    }

    @Test
    public void aTreeThatIsTooLargeIsCutAndCanStillBeRead() throws Exception {
        String rows = "<android.view.ViewGroup><android.widget.TextView text=\"Blue shoes\"/></android.view.ViewGroup>".repeat(1_000);
        FailedScreen.Tree tree = FailedScreen.withoutSecrets(screen(rows), 5_000);
        assertFalse(tree.complete());
        assertTrue(tree.xml().length() < 5_500, tree.xml().length() + " characters");
        assertTrue(parse(tree.xml()).getElementsByTagName("android.widget.TextView").getLength() > 30);
    }

    /** Apps made with web technology nest their elements deeply. */
    @Test(timeOut = 20_000)
    public void aDeepAndALargeTreeAreRead() throws Exception {
        String deep = kept("<android.view.View>".repeat(600) + "</android.view.View>".repeat(600));
        assertEquals(deep.split("<android.view.View").length - 1, 600);
        String element = field("com.shop:id/row", "Blue shoes", "password=\"false\" checked=\"false\" clickable=\"true\" enabled=\"true\"");
        kept(element.repeat(10_000).substring(0, element.length() * 4_000));
    }

    @Test(timeOut = 10_000)
    public void aDriverThatDoesNotAnswerIsNotWaitedForLong() throws Exception {
        WebDriver driver = mock(WebDriver.class);
        AtomicBoolean began = new AtomicBoolean();
        CountDownLatch ended = new CountDownLatch(1);
        when(driver.getPageSource()).thenAnswer(call -> {
            began.set(true);
            try {
                Thread.sleep(60_000);
                return "";
            } finally {
                ended.countDown();
            }
        });
        assertThrows(TimeoutException.class, () -> FailedScreen.source(driver, Duration.ofMillis(100)));
        // The call was ended as well. On a busy computer it did not even begin.
        assertTrue(!began.get() || ended.await(5, TimeUnit.SECONDS));
    }

    private static DriverConfiguration on(DriverType type) {
        return new DriverConfiguration(type, HeadlessMode.False, new MutableCapabilities(), false);
    }

    private static File picture(String name) throws Exception {
        Path folder = Path.of("target", "failed-screen-test");
        Files.createDirectories(folder);
        Files.deleteIfExists(folder.resolve(name + ".xml"));
        return folder.resolve(name + ".png").toFile();
    }

    private static AndroidDriver android(String source) {
        AndroidDriver driver = mock(AndroidDriver.class);
        when(driver.getPageSource()).thenReturn(source);
        when(driver.getCapabilities()).thenReturn(new MutableCapabilities(Map.of("platformName", "ANDROID",
                "appium:platformVersion", "15", "appium:deviceName", "R5CT1234567", "appium:deviceModel", "Pixel 9",
                "appium:deviceManufacturer", "Google", "appium:appPackage", "com.shop", "appium:appActivity", ".Main?>")));
        return driver;
    }

    @Test
    public void theFileSaysWhatItBelongsTo() throws Exception {
        File picture = picture("ANDROID-opens-1");
        FailedScreen.keep(android(screen("<android.view.View text=\"Cart\"/>")), on(MobileDriverType.Android), picture, "shop.Login.opens#0a1b2c3d");
        String text = Files.readString(picture.toPath().resolveSibling("ANDROID-opens-1.xml"));
        assertEquals(parse(text).getTagName(), "hierarchy");
        String line = text.lines().filter(row -> row.startsWith("<?ellithium-screen ")).findFirst().orElseThrow();
        JsonObject about = JsonParser.parseString(line.substring("<?ellithium-screen ".length(), line.length() - 2)).getAsJsonObject();
        assertEquals(about.get("schemaVersion").getAsInt(), RunReport.SCHEMA_VERSION);
        assertEquals(about.get("runId").getAsString(), RunReport.runId());
        assertEquals(about.get("testId").getAsString(), "shop.Login.opens#0a1b2c3d");
        assertEquals(about.get("device").toString(),
                "{\"platform\":\"Android\",\"version\":\"15\",\"name\":\"Pixel 9\",\"maker\":\"Google\"}");
        assertEquals(about.get("app").getAsString(), "com.shop");
        assertEquals(about.get("activity").getAsString(), ".Main?>", "a value cannot end the line");
        assertEquals(about.get("picture").getAsString(), "ANDROID-opens-1.png");
        assertTrue(about.get("complete").getAsBoolean());
        assertTrue(java.time.Instant.parse(about.get("time").getAsString()).isBefore(java.time.Instant.now().plusSeconds(1)));
        assertFalse(text.contains("R5CT1234567"), "the serial number of a phone says nothing about the failure");
    }

    @Test
    public void nothingIsKeptAndNothingFailsWithoutAnAppScreen() throws Exception {
        File picture = picture("nothing");
        File tree = new File(picture.getPath().replace(".png", ".xml"));
        AndroidDriver dead = mock(AndroidDriver.class);
        when(dead.getPageSource()).thenThrow(new NoSuchSessionException("the session is gone"));
        FailedScreen.keep(dead, on(MobileDriverType.Android), picture, "shop.Login.opens");
        FailedScreen.keep(android("<html><body/></html>"), on(MobileDriverType.Android), picture, "shop.Login.opens");
        FailedScreen.keep(android("<hierarchy><half"), on(MobileDriverType.Android), picture, "shop.Login.opens");
        FailedScreen.keep(android(null), on(MobileDriverType.IOS), picture, null);
        FailedScreen.keep(null, on(MobileDriverType.Android), picture, "shop.Login.opens");
        AndroidDriver browser = android(screen());
        FailedScreen.keep(browser, on(LocalDriverType.Chrome), picture, "shop.Login.opens");
        FailedScreen.keep(browser, null, picture, "shop.Login.opens");
        verify(browser, never()).getPageSource();
        assertFalse(tree.exists());
    }

    /** TestNG interrupts a test that reached its time limit. */
    @Test
    public void anInterruptedThreadStaysInterrupted() throws Exception {
        File picture = picture("interrupted");
        Thread.currentThread().interrupt();
        FailedScreen.keep(android(screen()), on(MobileDriverType.Android), picture, "shop.Login.opens");
        assertTrue(Thread.interrupted());
    }
}

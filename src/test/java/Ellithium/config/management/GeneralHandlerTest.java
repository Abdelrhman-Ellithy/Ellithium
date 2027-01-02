package Ellithium.config.management;

import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.LocalDriverConfig;
import Ellithium.core.driver.DriverConfiguration;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.driver.LocalDriverType;
import Ellithium.core.driver.MobileDriverType;
import io.appium.java_client.android.AndroidDriver;
import io.qameta.allure.model.Parameter;
import org.openqa.selenium.MutableCapabilities;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.WebDriverException;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GeneralHandlerTest {

    @Test
    public void testTestFailed_whenNoDriver_returnsNull() {
        // When no driver is bound to the thread, it safely returns null without throwing NPE
        File result = GeneralHandler.testFailed("chrome", "sampleTest");
        Assert.assertNull(result);

        // Also verify null arguments do not cause NPE
        File nullResult = GeneralHandler.testFailed(null, null);
        Assert.assertNull(nullResult);
    }

    private static final String SCREEN = "<hierarchy><android.widget.Button text=\"Save\"/></hierarchy>";

    private static AndroidDriver androidDriver() {
        AndroidDriver driver = mock(AndroidDriver.class);
        DriverFactory.adoptCurrentThread(driver, new DriverConfiguration(MobileDriverType.Android, HeadlessMode.False, new MutableCapabilities(), false));
        return driver;
    }

    /** The files of this failure, sorted by name. They are deleted, so that they do not stay among the real ones. */
    private static List<String> filesOf(String name) throws Exception {
        Path folder = Path.of(ConfigContext.getFailedScreenShotPath());
        try (Stream<Path> files = Files.list(folder)) {
            List<Path> mine = files.filter(file -> file.getFileName().toString().startsWith("ANDROID-" + name + "-")).sorted().toList();
            for (Path file : mine) Files.delete(file);
            return mine.stream().map(file -> file.getFileName().toString()).toList();
        }
    }

    @Test
    public void testTestFailed_onAPhone_keepsPictureAndElementTreeUnderOneName() throws Exception {
        AndroidDriver driver = androidDriver();
        try {
            File taken = File.createTempFile("screen", ".png");
            when(driver.getScreenshotAs(OutputType.FILE)).thenReturn(taken);
            when(driver.getPageSource()).thenReturn(SCREEN);
            File picture = GeneralHandler.testFailed("Android", "Is \"Save\" on a/b shown?");
            Assert.assertTrue(picture.exists());
            List<String> files = filesOf("Is _Save_ on a_b shown_");
            Assert.assertEquals(files.size(), 2, files.toString());
            Assert.assertEquals(files.get(0), picture.getName());
            Assert.assertEquals(files.get(1), picture.getName().replace(".png", ".xml"));
        } finally {
            DriverFactory.quitDriver();
        }
    }

    /** An app can forbid pictures of its screen, and then the tree is all there is. */
    @Test
    public void testTestFailed_withoutAPicture_stillKeepsTheElementTree() throws Exception {
        AndroidDriver driver = androidDriver();
        try {
            when(driver.getScreenshotAs(OutputType.FILE)).thenThrow(new WebDriverException("the screen is protected"));
            when(driver.getPageSource()).thenReturn(SCREEN);
            Assert.assertNull(GeneralHandler.testFailed("Android", "protectedScreen"));
            List<String> files = filesOf("protectedScreen");
            Assert.assertTrue(files.size() == 1 && files.getFirst().endsWith(".xml"), files.toString());
        } finally {
            DriverFactory.quitDriver();
        }
    }

    @Test
    public void testAttachBrowserConsoleLogs_whenNoDriver_doesNotThrow() {
        // Safe invocation when driver is null
        GeneralHandler.attachBrowserConsoleLogs();
    }

    @Test
    public void testGetParameters_whenNoDriverConfig_returnsEmptyList() {
        List<Parameter> params = GeneralHandler.getParameters();
        Assert.assertNotNull(params);
        // Without active driver, configuration is null, returns empty list
        Assert.assertTrue(params.isEmpty());
    }

    @Test
    public void testAddAttachments_attachesAndClearsLogsGracefully() {
        Ellithium.core.logging.Logger.info("Sample log entry for GeneralHandler test");
        GeneralHandler.addAttachments();
    }
}

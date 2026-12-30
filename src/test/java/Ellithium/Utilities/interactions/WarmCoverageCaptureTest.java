package Ellithium.Utilities.interactions;

import Ellithium.core.ai.healing.BaselineStore;
import io.appium.java_client.AppiumDriver;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.TimeoutException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.remote.RemoteWebElement;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Warm coverage of the wait, mouse and mobile success paths: the element the user's own locator resolved is captured as its
 * baseline exactly ONCE, after the wait has returned (never once per polling tick), a timed-out wait captures nothing, and a
 * failing capture never breaks the action (native Appium included). The baseline store is replaced by a static mock so the
 * number of capture calls is observed directly.
 */
public class WarmCoverageCaptureTest {

    private static final By LOCATOR = By.cssSelector("#target");
    private static final int POLL_MS = 10;

    private MockedStatic<BaselineStore> store;
    private WebDriver driver;
    private RemoteWebElement element;

    @BeforeMethod
    public void setUp() {
        store = Mockito.mockStatic(BaselineStore.class);
        driver = Mockito.mock(WebDriver.class, Mockito.withSettings().extraInterfaces(JavascriptExecutor.class));
        element = Mockito.mock(RemoteWebElement.class);
        Mockito.when(element.getId()).thenReturn("node-1");
        Mockito.when(element.isEnabled()).thenReturn(true);
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        store.close();
    }

    private void verifyCapturedOnce(By locator, WebElement el) {
        store.verify(() -> BaselineStore.capture(eq(driver), eq(locator), eq(el)), Mockito.times(1));
        store.verify(() -> BaselineStore.capture(any(WebDriver.class), any(By.class), any(WebElement.class)), Mockito.times(1));
    }

    @Test
    public void visibilityWaitCapturesOnceAfterSeveralPollingTicks() {
        Mockito.when(driver.findElement(LOCATOR)).thenReturn(element);
        Mockito.when(element.isDisplayed()).thenReturn(false, false, false, true);
        WebElement got = new WaitActions<>(driver).waitForElementToBeVisible(LOCATOR, 5, POLL_MS, false);
        Assert.assertSame(got, element);
        Mockito.verify(element, Mockito.atLeast(4)).isDisplayed();   // the wait really polled several times
        verifyCapturedOnce(LOCATOR, element);
    }

    @Test
    public void clickableWaitCapturesOnceAfterSeveralPollingTicks() {
        Mockito.when(driver.findElement(LOCATOR)).thenReturn(element);
        Mockito.when(element.isDisplayed()).thenReturn(false, false, true);
        WebElement got = new WaitActions<>(driver).waitForElementToBeClickable(LOCATOR, 5, POLL_MS, false);
        Assert.assertSame(got, element);
        Mockito.verify(element, Mockito.atLeast(3)).isDisplayed();
        verifyCapturedOnce(LOCATOR, element);
    }

    @Test
    public void presenceWaitCapturesOnceAfterSeveralPollingTicks() {
        Mockito.when(driver.findElement(LOCATOR))
                .thenThrow(new NoSuchElementException("not yet"))
                .thenThrow(new NoSuchElementException("not yet"))
                .thenReturn(element);
        WebElement got = new WaitActions<>(driver).waitForElementPresence(LOCATOR, 5, POLL_MS, false);
        Assert.assertSame(got, element);
        Mockito.verify(driver, Mockito.times(3)).findElement(LOCATOR);
        verifyCapturedOnce(LOCATOR, element);
    }

    @Test
    public void textWaitCapturesOnceOnTheReturnedElement() {
        Mockito.when(driver.findElement(LOCATOR)).thenReturn(element);
        Mockito.when(element.getText()).thenReturn("", "Loading", "Ready");
        WebElement got = new WaitActions<>(driver).waitForTextToBePresentInElement(LOCATOR, "Ready", 5, POLL_MS, false);
        Assert.assertSame(got, element);
        Mockito.verify(element, Mockito.times(3)).getText();
        verifyCapturedOnce(LOCATOR, element);
    }

    @Test
    public void aTimedOutWaitCapturesNothing() {
        Mockito.when(driver.findElement(LOCATOR)).thenReturn(element);
        Mockito.when(driver.findElements(any(By.class))).thenReturn(List.of());
        Mockito.when(element.isDisplayed()).thenReturn(false);
        Assert.assertThrows(TimeoutException.class,
                () -> new WaitActions<>(driver).waitForElementToBeVisible(LOCATOR, 1, 50, false));
        store.verify(() -> BaselineStore.capture(any(WebDriver.class), any(By.class), any(WebElement.class)), Mockito.never());
    }

    @Test
    public void aFailingCaptureNeverBreaksTheWait() {
        Mockito.when(driver.findElement(LOCATOR)).thenReturn(element);
        Mockito.when(element.isDisplayed()).thenReturn(true);
        store.when(() -> BaselineStore.capture(any(WebDriver.class), any(By.class), any(WebElement.class)))
                .thenThrow(new IllegalStateException("store unavailable"));
        Assert.assertSame(new WaitActions<>(driver).waitForElementToBeVisible(LOCATOR, 5, POLL_MS, false), element);
    }

    @Test
    public void nativeAppiumGestureCapturesItsTargetOnceAndSurvivesAFailingCapture() {
        AppiumDriver appium = Mockito.mock(AppiumDriver.class, Mockito.withSettings().extraInterfaces(JavascriptExecutor.class));
        RemoteWebElement button = Mockito.mock(RemoteWebElement.class);
        Mockito.when(button.getId()).thenReturn("native-1");
        Mockito.when(button.isDisplayed()).thenReturn(false, true);
        Mockito.when(button.isEnabled()).thenReturn(true);
        Mockito.when(button.getTagName()).thenReturn("XCUIElementTypeButton");
        Mockito.when(appium.findElement(LOCATOR)).thenReturn(button);
        Mockito.when(appium.findElements(LOCATOR)).thenReturn(List.of(button));
        Mockito.when(((JavascriptExecutor) appium).executeScript(Mockito.anyString(), Mockito.any()))
                .thenReturn(new java.util.HashMap<String, Object>());
        store.when(() -> BaselineStore.capture(any(WebDriver.class), any(By.class), any(WebElement.class)))
                .thenThrow(new IllegalStateException("native context has no capture script"));

        new MobileActions<>(appium).tap(LOCATOR);   // must not throw although the capture failed

        store.verify(() -> BaselineStore.capture(eq(appium), eq(LOCATOR), eq(button)), Mockito.times(1));
    }
}

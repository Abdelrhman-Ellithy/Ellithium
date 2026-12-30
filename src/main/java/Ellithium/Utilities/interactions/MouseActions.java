package Ellithium.Utilities.interactions;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.Keys;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.Actions;
import java.time.Duration;
public class MouseActions<T extends WebDriver> extends BaseActions<T> {
    
    public MouseActions(T driver) {
        super(driver);
    }

    private static By requireLocator(By locator, String paramName) {
        if (locator == null) {
            throw new IllegalArgumentException(paramName + " must not be null");
        }
        return locator;
    }

    /**
     * Hovers over an element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void hoverOverElement(By locator, int timeout) {
        requireLocator(locator, "locator");
        Reporter.log("Hovered over element: " + locator.toString(), LogLevel.INFO_BLUE);
        performWithStaleRetry(locator, timeout, WaitManager.getDefaultPollingTime(),
                el -> new Actions(driver).moveToElement(el).perform());
    }

    /**
     * Hovers over an element and clicks another element.
     * @param locatorToHover Element locator to hover
     * @param locatorToClick Element locator to click
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void hoverAndClick(By locatorToHover, By locatorToClick, int timeout, int pollingEvery) {
        requireLocator(locatorToHover, "locatorToHover");
        requireLocator(locatorToClick, "locatorToClick");
        Reporter.log("Waiting for element to hover: " + locatorToHover.toString(), LogLevel.INFO_BLUE);
        performWithStaleRetry(locatorToHover, timeout, pollingEvery, elementToHover -> {
            WebElement elementToClick = waitForVisibilityAndFindElement(locatorToClick, timeout, pollingEvery);
            new Actions(driver).moveToElement(elementToHover).click(elementToClick).perform();
        });
        Reporter.log("Hovered over " + locatorToHover + " and clicked " + locatorToClick, LogLevel.INFO_BLUE);
    }

    /**
     * Performs a drag and drop action from a source element to a target element.
     * @param sourceLocator Source element locator
     * @param targetLocator Target element locator
     */
    public void dragAndDrop(By sourceLocator, By targetLocator) {
        requireLocator(sourceLocator, "sourceLocator");
        requireLocator(targetLocator, "targetLocator");
        performWithStaleRetry(sourceLocator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime(),
                source -> {
                    WebElement target = waitForVisibilityAndFindElement(targetLocator,
                            WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
                    // clickAndHold(source) only auto-scrolls to source; if target isn't also in view,
                    // the mid-drag scroll to reach it is unreliable, so fit both in view up front here
                    // (behavior:'instant' so a page's scroll-behavior:smooth can't leave this mid-animation).
                    if (driver instanceof JavascriptExecutor js) {
                        try {
                            js.executeScript(
                                    "var a=arguments[0].getBoundingClientRect(),b=arguments[1].getBoundingClientRect();" +
                                    "var top=Math.min(a.top,b.top),bottom=Math.max(a.bottom,b.bottom);" +
                                    "window.scrollBy({top:(top+bottom)/2 - window.innerHeight/2, left:0, behavior:'instant'});",
                                    source, target);
                        } catch (WebDriverException ignored) {}
                    }
                    new Actions(driver).clickAndHold(source).moveToElement(target).release().perform();
                });
        Reporter.log("Drag and drop performed from " + sourceLocator + " to " + targetLocator, LogLevel.INFO_BLUE);
    }

    /**
     * Performs a drag and drop action by offset.
     * @param sourceLocator Source element locator
     * @param xOffset X offset to move
     * @param yOffset Y offset to move
     */
    public void dragAndDropByOffset(By sourceLocator, int xOffset, int yOffset) {
        requireLocator(sourceLocator, "sourceLocator");
        performWithStaleRetry(sourceLocator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime(),
                source -> new Actions(driver).clickAndHold(source).moveByOffset(xOffset, yOffset).release().perform());
        Reporter.log("Drag and drop performed with offset: X=" + xOffset + ", Y=" + yOffset, LogLevel.INFO_BLUE);
    }

    /**
     * Right-clicks on an element.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void rightClick(By locator, int timeout, int pollingEvery) {
        requireLocator(locator, "locator");
        Reporter.log("Waiting for element to right-click: " + locator.toString(), LogLevel.INFO_BLUE);
        performWithStaleRetry(locator, timeout, pollingEvery,
                el -> new Actions(driver).contextClick(el).perform());
        Reporter.log("Right-clicked on element: " + locator, LogLevel.INFO_BLUE);
    }

    /**
     * Double-clicks on an element.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void doubleClick(By locator, int timeout, int pollingEvery) {
        requireLocator(locator, "locator");
        Reporter.log("Waiting for element to double-click: " + locator.toString(), LogLevel.INFO_BLUE);
        // Explicit click-pause-click instead of the composite Actions.doubleClick(): under heavy CPU
        // contention its zero-gap press/release pairs can land too close together for the browser to
        // register a genuine dblclick, so a small deliberate gap here is more reliable than none.
        performWithStaleRetry(locator, timeout, pollingEvery,
                el -> new Actions(driver).click(el).pause(Duration.ofMillis(50)).click(el).perform());
        Reporter.log("Double-clicked on element: " + locator, LogLevel.INFO_BLUE);
    }

    /**
     * Moves a slider to a specific value.
     * @param sliderLocator Slider element locator
     * @param rangeLocator Range element locator
     * @param targetValue Target value to move the slider to
     * @return The final value of the slider
     */
    public float moveSliderTo(By sliderLocator, By rangeLocator, float targetValue) {
        // returns a value only: a slider healed in another frame is moved there, then the caller is back in its own frame
        return inActionScope(() -> moveSliderToInScope(sliderLocator, rangeLocator, targetValue));
    }

    private float moveSliderToInScope(By sliderLocator, By rangeLocator, float targetValue) {

        requireLocator(sliderLocator, "sliderLocator");
        requireLocator(rangeLocator, "rangeLocator");
        final float EPSILON = 0.01f;
        // Cache element references; only re-locate on StaleElementReferenceException.
        // Previous implementation re-called findWebElement (= driver.findElement + capture JS)
        // on every step — up to 6 CDP round-trips per iteration × 10,000 steps = 60,000 calls.
        // Now: 2 CDP calls per step (getText + sendKeys) regardless of slider range.
        WebElement slider = waitForVisibilityAndFindElement(sliderLocator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
        WebElement range  = waitForVisibilityAndFindElement(rangeLocator,  WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
        int steps = 0;
        while (steps++ < 5000) {
            try {
                String raw = range.getText();
                if (raw == null || raw.isBlank()) continue;
                if (Math.abs(Float.parseFloat(raw)) <= EPSILON) break;
                slider.sendKeys(Keys.ARROW_LEFT);
            } catch (WebDriverException e) {
                if (SeleniumFailurePolicy.isTerminal(e)) throw e;
                slider = findWebElement(sliderLocator);
                range  = findWebElement(rangeLocator);
            } catch (NumberFormatException e) {
                Reporter.log("moveSliderTo: non-numeric slider value during reset: " + e.getMessage(), LogLevel.WARN);
            }
        }
        if (steps > 5000) Reporter.log("moveSliderTo: reset loop exhausted without reaching zero", LogLevel.WARN);
        steps = 0;
        while (steps++ < 5000) {
            try {
                String raw = range.getText();
                if (raw == null || raw.isBlank()) continue;
                if (Math.abs(Float.parseFloat(raw) - targetValue) <= EPSILON) break;
                slider.sendKeys(Keys.ARROW_RIGHT);
            } catch (WebDriverException e) {
                if (SeleniumFailurePolicy.isTerminal(e)) throw e;
                slider = findWebElement(sliderLocator);
                range  = findWebElement(rangeLocator);
            } catch (NumberFormatException e) {
                Reporter.log("moveSliderTo: non-numeric slider value during seek: " + e.getMessage(), LogLevel.WARN);
            }
        }
        if (steps > 5000) Reporter.log("moveSliderTo: target loop exhausted without reaching " + targetValue, LogLevel.WARN);
        try {
            float finalValue = Float.parseFloat(range.getText());
            Reporter.log("Slider moved to: " + finalValue, LogLevel.INFO_BLUE);
            return finalValue;
        } catch (WebDriverException e) {
            if (SeleniumFailurePolicy.isTerminal(e)) throw e;
            try {
                float finalValue = Float.parseFloat(findWebElement(rangeLocator).getText());
                Reporter.log("Slider moved to: " + finalValue, LogLevel.INFO_BLUE);
                return finalValue;
            } catch (Exception ex) {
                Reporter.log("moveSliderTo: unable to parse slider final value after recovery: " + ex.getMessage(), LogLevel.WARN);
                return targetValue;
            }
        } catch (NumberFormatException e) {
            try {
                float finalValue = Float.parseFloat(findWebElement(rangeLocator).getText());
                Reporter.log("Slider moved to: " + finalValue, LogLevel.INFO_BLUE);
                return finalValue;
            } catch (Exception ex) {
                Reporter.log("moveSliderTo: unable to parse slider final value: " + ex.getMessage(), LogLevel.WARN);
                return targetValue;
            }
        }
    }

    /**
     * Moves a slider by offset.
     * @param sliderLocator Slider element locator
     * @param xOffset X offset to move
     * @param yOffset Y offset to move
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void moveSliderByOffset(By sliderLocator, int xOffset, int yOffset, int timeout, int pollingEvery) {
        requireLocator(sliderLocator, "sliderLocator");
        Reporter.log("Waiting for slider to be visible: " + sliderLocator.toString(), LogLevel.INFO_BLUE);
        performWithStaleRetry(sliderLocator, timeout, pollingEvery,
                slider -> new Actions(driver).clickAndHold(slider).moveByOffset(xOffset, yOffset).release().perform());
        Reporter.log("Slider moved by offset: X=" + xOffset + ", Y=" + yOffset, LogLevel.INFO_BLUE);
    }

    /**
     * Hovers over an element with default timeout.
     * @param locator Element locator
     */
    public void hoverOverElement(By locator) {
        hoverOverElement(locator, WaitManager.getDefaultTimeout());
    }

    /**
     * Hovers over an element and clicks another element with specified timeout.
     * @param locatorToHover Element locator to hover
     * @param locatorToClick Element locator to click
     * @param timeout Maximum wait time in seconds
     */
    public void hoverAndClick(By locatorToHover, By locatorToClick, int timeout) {
        hoverAndClick(locatorToHover, locatorToClick, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Hovers over an element and clicks another element with default timeout and polling time.
     * @param locatorToHover Element locator to hover
     * @param locatorToClick Element locator to click
     */
    public void hoverAndClick(By locatorToHover, By locatorToClick) {
        hoverAndClick(locatorToHover, locatorToClick, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Right-clicks on an element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void rightClick(By locator, int timeout) {
        rightClick(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Right-clicks on an element with default timeout and polling time.
     * @param locator Element locator
     */
    public void rightClick(By locator) {
        rightClick(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Double-clicks on an element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void doubleClick(By locator, int timeout) {
        doubleClick(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Double-clicks on an element with default timeout and polling time.
     * @param locator Element locator
     */
    public void doubleClick(By locator) {
        doubleClick(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Moves a slider by offset with default timeout and polling time.
     * @param sliderLocator Slider element locator
     * @param xOffset X offset to move
     * @param yOffset Y offset to move
     */
    public void moveSliderByOffset(By sliderLocator, int xOffset, int yOffset) {
        moveSliderByOffset(sliderLocator, xOffset, yOffset, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
}

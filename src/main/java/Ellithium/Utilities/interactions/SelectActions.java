package Ellithium.Utilities.interactions;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.Select;

import java.util.List;

public class SelectActions<T extends WebDriver> extends BaseActions<T> {

    public SelectActions(T driver) {
        super(driver);
    }

    private static By requireLocator(By locator) {
        if (locator == null) {
            throw new IllegalArgumentException("locator must not be null");
        }
        return locator;
    }

    /**
     * Selects a dropdown option by visible text.
     * @param locator Dropdown element locator
     * @param option Text of the option to select
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void selectDropdownByText(By locator, String option, int timeout, int pollingEvery) {
        requireLocator(locator);
        java.util.Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, option));
        try {
            performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).selectByVisibleText(option));
        } finally {
            CallSiteIntent.restore(outer);
        }
        Reporter.log("Selecting Dropdown Option By Text From Element: ", LogLevel.INFO_BLUE, locator.toString());
    }

    /**
     * Selects a dropdown option by value.
     * @param locator Dropdown element locator
     * @param value Value of the option to select
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void selectDropdownByValue(By locator, String value, int timeout, int pollingEvery) {
        requireLocator(locator);
        java.util.Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_VALUE, value));
        try {
            performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).selectByValue(value));
        } finally {
            CallSiteIntent.restore(outer);
        }
        Reporter.log("Selecting Dropdown Option By Value From Element: ", LogLevel.INFO_BLUE, locator.toString());
    }

    /**
     * Selects a dropdown option by index.
     * @param locator Dropdown element locator
     * @param index Index of the option to select
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void selectDropdownByIndex(By locator, int index, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Selecting Dropdown Option By Index: " + index + " From Element: ", LogLevel.INFO_BLUE, locator.toString());
        performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).selectByIndex(index));
    }

    /**
     * Deselects all options from a multi-select dropdown.
     * @param locator Dropdown element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void deselectAll(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Deselecting All Options From Element: ", LogLevel.INFO_BLUE, locator.toString());
        performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).deselectAll());
    }

    /**
     * Deselects a dropdown option by visible text.
     * @param locator Dropdown element locator
     * @param option Text of the option to deselect
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void deselectDropdownByText(By locator, String option, int timeout, int pollingEvery) {
        requireLocator(locator);
        performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).deselectByVisibleText(option));
        Reporter.log("Deselecting Dropdown Option By Text From Element: ", LogLevel.INFO_BLUE, locator.toString());
    }

    /**
     * Deselects a dropdown option by value.
     * @param locator Dropdown element locator
     * @param value Value of the option to deselect
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void deselectDropdownByValue(By locator, String value, int timeout, int pollingEvery) {
        requireLocator(locator);
        performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).deselectByValue(value));
        Reporter.log("Deselecting Dropdown Option By Value From Element: ", LogLevel.INFO_BLUE, locator.toString());
    }

    /**
     * Deselects a dropdown option by index.
     * @param locator Dropdown element locator
     * @param index Index of the option to deselect
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void deselectDropdownByIndex(By locator, int index, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Deselecting Dropdown Option By Index: " + index + " From Element: ", LogLevel.INFO_BLUE, locator.toString());
        performWithStaleRetry(locator, timeout, pollingEvery, el -> new Select(el).deselectByIndex(index));
    }

    /**
     * Retrieves the selected options' texts from a dropdown.
     * @param locator Dropdown element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return List of selected options' texts
     */
    public List<String> getDropdownSelectedOptions(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting Dropdown Selected Options: ", LogLevel.INFO_BLUE, locator.toString());
        return performAndGet(locator, timeout, pollingEvery,
                el -> new Select(el).getAllSelectedOptions().stream().map(WebElement::getText).toList());
    }

    /**
     * Selects a dropdown option by text for multiple elements.
     * @param locator Element locator
     * @param option Option to select
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void selectDropdownByTextForMultipleElements(By locator, String option, int timeout, int pollingEvery) {
        // a dropdown set healed in another frame is used there, then the caller is back in its own frame
        inActionScopeRun(() -> selectDropdownByTextForMultipleElementsInScope(locator, option, timeout, pollingEvery));
    }

    private void selectDropdownByTextForMultipleElementsInScope(By locator, String option, int timeout, int pollingEvery) {

        requireLocator(locator);
        Reporter.log("Selecting dropdown option by text for multiple elements for locator: " + locator.toString(), LogLevel.INFO_BLUE);
        waitForVisibilityAndFindElements(locator, timeout, pollingEvery);
        forEachSelectElementSafely(locator, select -> select.selectByVisibleText(option));
    }

    // Overloaded methods with default timeouts

    /**
     * Selects a dropdown option by visible text with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param option Text of the option to select
     */
    public void selectDropdownByText(By locator, String option) {
        selectDropdownByText(locator, option, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Selects a dropdown option by value with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param value Value of the option to select
     */
    public void selectDropdownByValue(By locator, String value) {
        selectDropdownByValue(locator, value, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Selects a dropdown option by index with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param index Index of the option to select
     */
    public void selectDropdownByIndex(By locator, int index) {
        selectDropdownByIndex(locator, index, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the selected options' texts from a dropdown with default timeout and polling time.
     * @param locator Dropdown element locator
     * @return List of selected options' texts
     */
    public List<String> getDropdownSelectedOptions(By locator) {
        return getDropdownSelectedOptions(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the selected options' texts from a dropdown with specified timeout.
     * @param locator Dropdown element locator
     * @param timeout Maximum wait time in seconds
     * @return List of selected options' texts
     */
    public List<String> getDropdownSelectedOptions(By locator, int timeout) {
        return getDropdownSelectedOptions(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Selects a dropdown option by text for multiple elements with default timeout and polling time.
     * @param locator Element locator
     * @param option Option to select
     */
    public void selectDropdownByTextForMultipleElements(By locator, String option) {
        selectDropdownByTextForMultipleElements(locator, option, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Selects a dropdown option by text for multiple elements with specified timeout.
     * @param locator Element locator
     * @param option Option to select
     * @param timeout Maximum wait time in seconds
     */
    public void selectDropdownByTextForMultipleElements(By locator, String option, int timeout) {
        selectDropdownByTextForMultipleElements(locator, option, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Deselects all options from a multi-select dropdown with default timeout and polling time.
     * @param locator Dropdown element locator
     */
    public void deselectAll(By locator) {
        deselectAll(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Deselects a dropdown option by visible text with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param option Text of the option to deselect
     */
    public void deselectDropdownByText(By locator, String option) {
        deselectDropdownByText(locator, option, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Deselects a dropdown option by value with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param value Value of the option to deselect
     */
    public void deselectDropdownByValue(By locator, String value) {
        deselectDropdownByValue(locator, value, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Deselects a dropdown option by index with default timeout and polling time.
     * @param locator Dropdown element locator
     * @param index Index of the option to deselect
     */
    public void deselectDropdownByIndex(By locator, int index) {
        deselectDropdownByIndex(locator, index, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
}

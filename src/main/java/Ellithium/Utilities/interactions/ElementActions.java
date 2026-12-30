package Ellithium.Utilities.interactions;

import Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.*;
import java.io.File;
import java.util.List;

public class ElementActions<T extends WebDriver> extends BaseActions<T> {
    
    public ElementActions(T driver) {
        super(driver);
    }

    private static By requireLocator(By locator) {
        if (locator == null) {
            throw new IllegalArgumentException("locator must not be null");
        }
        return locator;
    }

    /**
     * Finds a single WebElement with an explicit semantic action category.
     * When self-healing is triggered, this guarantees the healer operates with the exact
     * semantic intent (e.g., CLICK, TYPE, SELECT, READ, CHECK, WAIT).
     *
     * @param locator  Element locator
     * @param category Intended action category
     * @return The found or healed WebElement
     */
    public WebElement findWebElement(By locator, ElementCategory category) {
        return super.findWebElement(requireLocator(locator), category);
    }

    /**
     * Finds a single WebElement with an explicit action method name (e.g. "clickOnElement", "sendData").
     *
     * @param locator            Element locator
     * @param explicitActionType Canonical action name
     * @return The found or healed WebElement
     */
    public WebElement findWebElement(By locator, String explicitActionType) {
        return super.findWebElement(requireLocator(locator), explicitActionType);
    }

    /**
     * Finds all WebElements matching the given locator with an explicit action category.
     *
     * @param locator  Element locator
     * @param category Intended action category
     * @return List of found or healed WebElements
     */
    public List<WebElement> findWebElements(By locator, ElementCategory category) {
        return super.findWebElements(requireLocator(locator), category);
    }

    /**
     * Finds all WebElements matching the given locator with an explicit action type name.
     *
     * @param locator            Element locator
     * @param explicitActionType Canonical action name
     * @return List of found or healed WebElements
     */
    public List<WebElement> findWebElements(By locator, String explicitActionType) {
        return super.findWebElements(requireLocator(locator), explicitActionType);
    }

    /**
     * Finds a WebElement intended for click interactions (button, link, menu item, toggle).
     * Automatically prioritizes clickable semantic strategies in Tier 1 and appends
     * click intent tokens in Tier 2 ONNX bi-encoder queries.
     *
     * @param locator Element locator
     * @return Clickable WebElement
     */
    public WebElement findClickableElement(By locator) {
        return findWebElement(locator, ElementCategory.CLICK);
    }

    /**
     * Finds a WebElement intended for text input (input, textarea, contenteditable).
     * Automatically prioritizes input strategies in Tier 1, appends typing intent tokens
     * in Tier 2 ONNX bi-encoder queries, and applies text-control unwrapping.
     *
     * @param locator Element locator
     * @return Text input WebElement
     */
    public WebElement findInputElement(By locator) {
        return findWebElement(locator, ElementCategory.TYPE);
    }

    /**
     * Finds a WebElement intended for text extraction or inspection (headings, labels, table cells).
     * Automatically targets readable DOM nodes and text containers.
     *
     * @param locator Element locator
     * @return Readable WebElement
     */
    public WebElement findReadableElement(By locator) {
        return findWebElement(locator, ElementCategory.READ);
    }

    /**
     * Finds a WebElement intended for dropdown / select interaction.
     *
     * @param locator Element locator
     * @return Select dropdown WebElement
     */
    public WebElement findSelectableElement(By locator) {
        return findWebElement(locator, ElementCategory.SELECT);
    }

    /**
     * Sends text data to an element after waiting for it to be visible.
     * @param locator Element locator
     * @param data Text to send
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void sendData(By locator, String data, int timeout, int pollingEvery) {
        requireLocator(locator);
        // the kind of value typed (never the value) helps a heal without a baseline find the right field; no extra stack frame
        java.util.Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.PAYLOAD_KIND, CallSiteIntent.payloadKind(data)));
        try {
            performWithStaleRetry(locator, timeout, pollingEvery, el -> { el.clear(); el.sendKeys(data); });
        } finally {
            CallSiteIntent.restore(outer);
        }
    }

    /**
     * Sends keyboard keys to an element after waiting for it to be visible.
     * @param locator Element locator
     * @param data Keys to send
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void sendData(By locator, Keys data, int timeout, int pollingEvery) {
        requireLocator(locator);
        performWithStaleRetry(locator, timeout, pollingEvery, el -> { el.clear(); el.sendKeys(data); });
    }

    /**
     * Clicks an element after waiting for it to be visible.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void clickOnElement(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        By key = normalizeLocator(locator);
        performWithStaleRetry(locator, timeout, pollingEvery, el -> ClickEffectMonitor.click(driver, key, el));
    }

    /**
     * Retrieves text from an element after waiting for it to be visible.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return Text content of the element
     */
    public String getText(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        return performAndGet(locator, timeout, pollingEvery, WebElement::getText);
    }

    /**
     * Gets the text from multiple elements.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return List of text from the elements
     */
    public List<String> getTextFromMultipleElements(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting text from multiple elements located: ", LogLevel.INFO_BLUE, locator.toString());
        return inActionScope(() -> {
            waitForVisibilityAndFindElements(locator, timeout, pollingEvery);
            return mapElementsSafely(locator, WebElement::getText);
        });
    }

    /**
     * Gets the value of an attribute from multiple elements.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return List of attribute values from the elements
     */
    public List<String> getAttributeFromMultipleElements(By locator, String attribute, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting Attribute from multiple elements located: ", LogLevel.INFO_BLUE, locator.toString());
        return inActionScope(() -> {
            waitForVisibilityAndFindElements(locator, timeout, pollingEvery);
            return mapElementsSafely(locator, el -> el.getDomAttribute(attribute));
        });
    }
    /**
     * Gets the value of a property from multiple elements.
     * @param locator Element locator
     * @param property Property name
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return List of attribute values from the elements
     */
    public List<String> getPropertyFromMultipleElements(By locator, String property, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting Property from multiple elements located: ", LogLevel.INFO_BLUE, locator.toString());
        return inActionScope(() -> {
            waitForVisibilityAndFindElements(locator, timeout, pollingEvery);
            return mapElementsSafely(locator, el -> el.getDomProperty(property));
        });
    }

    /**
     * Clicks on multiple elements.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void clickOnMultipleElements(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        inActionScopeRun(() -> {
            waitForVisibilityAndFindElements(locator, timeout, pollingEvery);
            Reporter.log("Clicking on multiple elements located: ", LogLevel.INFO_BLUE, locator.toString());
            forEachElementSafely(locator, WebElement::click);
        });
    }

    /**
     * Retrieves the value of an attribute from an element.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return The attribute value
     */
    public String getAttributeValue(By locator, String attribute, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting Attribute: '" + attribute + "' from Element: " + locator.toString(), LogLevel.INFO_BLUE);
        java.util.Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.ATTRIBUTE, attribute));
        try {
            return performAndGet(locator, timeout, pollingEvery, el -> el.getDomAttribute(attribute), false);
        } finally {
            CallSiteIntent.restore(outer);
        }
    }

    /**
     * Retrieves the value of a Property from an element.
     * @param locator Element locator
     * @param property Property name
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return The attribute value
     */
    public String getPropertyValue(By locator, String property, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Getting Property: '" + property + "' from Element: " + locator.toString(), LogLevel.INFO_BLUE);
        return performAndGet(locator, timeout, pollingEvery, el -> el.getDomProperty(property), false);
    }

    // Overloaded methods with default timeouts

    /**
     * Sends text data to an element with default timeout and polling time.
     * @param locator Element locator
     * @param data Text to send
     */
    public void sendData(By locator, String data) {
        sendData(locator, data, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Sends text data to an element with specified timeout.
     * @param locator Element locator
     * @param data Text to send
     * @param timeout Maximum wait time in seconds
     */
    public void sendData(By locator, String data, int timeout) {
        sendData(locator, data, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Sends keyboard keys to an element with default timeout and polling time.
     * @param locator Element locator
     * @param data Keys to send
     */
    public void sendData(By locator, Keys data) {
        sendData(locator, data, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Sends keyboard keys to an element with specified timeout.
     * @param locator Element locator
     * @param data Keys to send
     * @param timeout Maximum wait time in seconds
     */
    public void sendData(By locator, Keys data, int timeout) {
        sendData(locator, data, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Clicks an element with default timeout and polling time.
     * @param locator Element locator
     */
    public void clickOnElement(By locator) {
        clickOnElement(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Clicks an element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void clickOnElement(By locator, int timeout) {
        clickOnElement(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves text from an element with default timeout and polling time.
     * @param locator Element locator
     * @return Text content of the element
     */
    public String getText(By locator) {
        return getText(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves text from an element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return Text content of the element
     */
    public String getText(By locator, int timeout) {
        return getText(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the text from multiple elements with default timeout and polling time.
     * @param locator Element locator
     * @return List of text from the elements
     */
    public List<String> getTextFromMultipleElements(By locator) {
        return getTextFromMultipleElements(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the text from multiple elements with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return List of text from the elements
     */
    public List<String> getTextFromMultipleElements(By locator, int timeout) {
        return getTextFromMultipleElements(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the value of an attribute from multiple elements with default timeout and polling time.
     * @param locator Element locator
     * @param attribute Attribute name
     * @return List of attribute values from the elements
     */
    public List<String> getAttributeFromMultipleElements(By locator, String attribute) {
        return getAttributeFromMultipleElements(locator, attribute, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the value of an attribute from multiple elements with specified timeout.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param timeout Maximum wait time in seconds
     * @return List of attribute values from the elements
     */
    public List<String> getAttributeFromMultipleElements(By locator, String attribute, int timeout) {
        return getAttributeFromMultipleElements(locator, attribute, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the value of a property from multiple elements with default timeout and polling time.
     * @param locator Element locator
     * @param property Attribute name
     * @return List of attribute values from the elements
     */
    public List<String> getPropertyFromMultipleElements(By locator, String property) {
        return getPropertyFromMultipleElements(locator, property, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Gets the value of a property from multiple elements with specified timeout.
     * @param locator Element locator
     * @param property Attribute name
     * @param timeout Maximum wait time in seconds
     * @return List of attribute values from the elements
     */
    public List<String> getPropertyFromMultipleElements(By locator, String property, int timeout) {
        return getPropertyFromMultipleElements(locator, property, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Clicks on multiple elements with default timeout and polling time.
     * @param locator Element locator
     */
    public void clickOnMultipleElements(By locator) {
        clickOnMultipleElements(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Clicks on multiple elements with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void clickOnMultipleElements(By locator, int timeout) {
        clickOnMultipleElements(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the value of an attribute from an element with default timeout and polling time.
     * @param locator Element locator
     * @param attribute Attribute name
     * @return The attribute value
     */
    public String getAttributeValue(By locator, String attribute) {
        return getAttributeValue(locator, attribute, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the value of an attribute from an element with specified timeout.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param timeout Maximum wait time in seconds
     * @return The attribute value
     */
    public String getAttributeValue(By locator, String attribute, int timeout) {
        return getAttributeValue(locator, attribute, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the value of a property from an element with default timeout and polling time.
     * @param locator Element locator
     * @param property Attribute name
     * @return The attribute value
     */
    public String getPropertyValue(By locator, String property) {
        return getPropertyValue(locator, property, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Retrieves the value of a property from an element with specified timeout.
     * @param locator Element locator
     * @param property Property name
     * @param timeout Maximum wait time in seconds
     * @return The property value
     */
    public String getPropertyValue(By locator, String property, int timeout) {
        return getPropertyValue(locator, property, timeout, WaitManager.getDefaultPollingTime());
    }


    /**
     * Uploads a file using sendKeys method.
     * Works with input elements of type 'file'.
     * @param fileUploadLocator Locator for the file input element
     * @param filePath Absolute path to the file to upload
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @throws IllegalArgumentException if file does not exist
     */
    public void uploadFile(By fileUploadLocator, String filePath, int timeout, int pollingEvery) {
        requireLocator(fileUploadLocator);
        if (filePath == null || filePath.trim().isEmpty()) {
            throw new IllegalArgumentException("filePath must not be null or blank");
        }
        File file = new File(filePath);
        if (!file.exists()) {
            throw new IllegalArgumentException("File does not exist: " + filePath);
        }
        performWithStaleRetry(fileUploadLocator, timeout, pollingEvery,
                el -> el.sendKeys(file.getAbsolutePath()));
        Reporter.log("File uploaded successfully: " + file.getName(), LogLevel.INFO_BLUE);
    }

    /**
     * Uploads multiple files simultaneously.
     * Works with input elements that support multiple file uploads.
     * @param fileUploadLocator Locator for the file input element
     * @param filePaths Array of absolute file paths to upload
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @throws IllegalArgumentException if any file does not exist
     */
    public void uploadMultipleFiles(By fileUploadLocator, String[] filePaths, int timeout, int pollingEvery) {
        requireLocator(fileUploadLocator);
        if (filePaths == null || filePaths.length == 0) {
            Reporter.log("uploadMultipleFiles: filePaths must not be null or empty", LogLevel.ERROR);
            throw new IllegalArgumentException("filePaths must not be null or empty");
        }
        String pathsString = buildFilePathsString(filePaths);
        performWithStaleRetry(fileUploadLocator, timeout, pollingEvery,
                el -> el.sendKeys(pathsString));
        Reporter.log("Multiple files uploaded successfully", LogLevel.INFO_BLUE);
    }
    
    private String buildFilePathsString(String[] filePaths) {
        StringBuilder paths = new StringBuilder();
        for (String filePath : filePaths) {
            if (filePath == null || filePath.trim().isEmpty()) {
                throw new IllegalArgumentException("filePath in array must not be null or blank");
            }
            File file = new File(filePath);
            if (!file.exists()) {
                throw new IllegalArgumentException("File does not exist: " + filePath);
            }
            paths.append(file.getAbsolutePath()).append("\n");
        }
        return paths.toString().trim();
    }

    
    /**
     * Uploads a file using default timeout and polling time.
     * @param fileUploadLocator Locator for the file input element
     * @param filePath Absolute path to the file to upload
     */
    public void uploadFile(By fileUploadLocator, String filePath) {
        uploadFile(fileUploadLocator, filePath, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Uploads multiple files with default timeout and polling time.
     * @param fileUploadLocator Locator for the file input element
     * @param filePaths Array of absolute file paths to upload
     */
    public void uploadMultipleFiles(By fileUploadLocator, String[] filePaths) {
        uploadMultipleFiles(fileUploadLocator, filePaths, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
    /**
     * Checks if an element is present in the DOM within the specified time, with an explicit
     * healing switch. As a pure existence probe, healing defaults to {@code false} in the other
     * overloads so a genuinely-absent element reads as absent; pass {@code heal=true} to opt a
     * specific call into the healing cascade (resolving a renamed locator to its match).
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @param heal whether to attempt healing when the locator never resolves
     * @return true if the element is present, false otherwise
     */
    public boolean isElementPresent(By locator, int timeout, int pollingEvery, boolean heal) {
        requireLocator(locator);
        Reporter.log("Element present check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery, el -> Boolean.TRUE, Boolean.FALSE, heal);
    }

    /**
     * Checks if an element is present in the DOM within the specified time.
     * Healing is not attempted (existence probe); use the {@code heal} overload to opt in.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if the element is present, false otherwise
     */
    public boolean isElementPresent(By locator, int timeout, int pollingEvery) {
        return isElementPresent(locator, timeout, pollingEvery, false);
    }

    /**
     * Checks if an element is present in the DOM with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return true if the element is present, false otherwise
     */
    public boolean isElementPresent(By locator, int timeout) {
        return isElementPresent(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is present in the DOM with default timeout and polling time.
     * @param locator Element locator
     * @return true if the element is present, false otherwise
     */
    public boolean isElementPresent(By locator) {
        return isElementPresent(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is displayed within the specified time.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if the element is displayed, false otherwise
     */
    public boolean isElementDisplayed(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Element is displayed check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery, WebElement::isDisplayed, false);
    }

    /**
     * Checks if an element is displayed with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return true if the element is displayed, false otherwise
     */
    public boolean isElementDisplayed(By locator, int timeout) {
        return isElementDisplayed(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is displayed with default timeout and polling time.
     * @param locator Element locator
     * @return true if the element is displayed, false otherwise
     */
    public boolean isElementDisplayed(By locator) {
        return isElementDisplayed(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is enabled within the specified time.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if the element is enabled, false otherwise
     */
    public boolean isElementEnabled(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Element is enabled check: " + locator, LogLevel.INFO_BLUE);
        // a missing locator may reuse a heal already made for it in this run; a state query never starts a new heal
        return stateQueryOrDefault(locator, timeout, pollingEvery, WebElement::isEnabled, false, this::enablableControl);
    }

    /**
     * Checks if an element is enabled with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return true if the element is enabled, false otherwise
     */
    public boolean isElementEnabled(By locator, int timeout) {
        return isElementEnabled(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is enabled with default timeout and polling time.
     * @param locator Element locator
     * @return true if the element is enabled, false otherwise
     */
    public boolean isElementEnabled(By locator) {
        return isElementEnabled(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is selected within the specified time.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if the element is selected, false otherwise
     */
    public boolean isElementSelected(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Element is selected check: " + locator, LogLevel.INFO_BLUE);
        // a missing locator may reuse a heal already made for it in this run (read on the native control); never a new heal
        return stateQueryOrDefault(locator, timeout, pollingEvery, WebElement::isSelected, false, this::nativeSelectable);
    }

    /**
     * Checks if an element is selected with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return true if the element is selected, false otherwise
     */
    public boolean isElementSelected(By locator, int timeout) {
        return isElementSelected(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is selected with default timeout and polling time.
     * @param locator Element locator
     * @return true if the element is selected, false otherwise
     */
    public boolean isElementSelected(By locator) {
        return isElementSelected(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is clickable within the specified time.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if the element is clickable, false otherwise
     */
    public boolean isElementClickable(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Element is clickable check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery,
                el -> el.isDisplayed() && el.isEnabled(), false);
    }

    /**
     * Checks if an element is clickable with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @return true if the element is clickable, false otherwise
     */
    public boolean isElementClickable(By locator, int timeout) {
        return isElementClickable(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if an element is clickable with default timeout and polling time.
     * @param locator Element locator
     * @return true if the element is clickable, false otherwise
     */
    public boolean isElementClickable(By locator) {
        return isElementClickable(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
    /**
     * Clears the content of an input element after waiting for it to be visible.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void clearElement(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        try {
            performWithStaleRetry(locator, timeout, pollingEvery, WebElement::clear);
        } catch (TimeoutException e) {
            Reporter.log("Clear failed – element not visible within timeout: " + locator + " | " + e.getMessage(), LogLevel.ERROR);
            throw e;
        } catch (Exception e) {
            Reporter.log("Clear failed: " + e.getMessage(), LogLevel.ERROR);
            throw e;
        }
    }

    /**
     * Clears the content of an input element with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void clearElement(By locator, int timeout) {
        clearElement(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Clears the content of an input element with default timeout and polling time.
     * @param locator Element locator
     */
    public void clearElement(By locator) {
        clearElement(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    /**
     * Scrolls the element into view using JavaScript.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     */
    public void scrollIntoView(By locator, int timeout, int pollingEvery) {
        requireLocator(locator);
        requireJavascriptContext("scrollIntoView");
        performWithStaleRetry(locator, timeout, pollingEvery,
                el -> ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView(true);", el));
        Reporter.log("Scrolled into view: " + locator, LogLevel.INFO_BLUE);
    }

    /**
     * Scrolls the element into view with specified timeout.
     * @param locator Element locator
     * @param timeout Maximum wait time in seconds
     */
    public void scrollIntoView(By locator, int timeout) {
        scrollIntoView(locator, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Scrolls the element into view with default timeout and polling time.
     * @param locator Element locator
     */
    public void scrollIntoView(By locator) {
        scrollIntoView(locator, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
    /**
     * Checks if the element's text contains the specified substring.
     * @param locator Element locator
     * @param substring Substring to check
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if text contains substring, false otherwise
     */
    public boolean isTextContains(By locator, String substring, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Text contains '" + substring + "' check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery,
                el -> el.getText() != null && substring != null && el.getText().contains(substring), false);
    }

    /**
     * Checks if the element's text contains the specified substring with specified timeout.
     * @param locator Element locator
     * @param substring Substring to check
     * @param timeout Maximum wait time in seconds
     * @return true if text contains substring, false otherwise
     */
    public boolean isTextContains(By locator, String substring, int timeout) {
        return isTextContains(locator, substring, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if the element's text contains the specified substring with default timeout and polling time.
     * @param locator Element locator
     * @param substring Substring to check
     * @return true if text contains substring, false otherwise
     */
    public boolean isTextContains(By locator, String substring) {
        return isTextContains(locator, substring, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
    /**
     * Checks if the element's attribute contains the specified substring.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param substring Substring to check
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if attribute contains substring, false otherwise
     */
    public boolean isAttributeContains(By locator, String attribute, String substring, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Attribute '" + attribute + "' contains '" + substring + "' check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery, el -> {
            String v = el.getDomAttribute(attribute);
            return v != null && substring != null && v.contains(substring);
        }, false);
    }

    /**
     * Checks if the element's attribute contains the specified substring with specified timeout.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param substring Substring to check
     * @param timeout Maximum wait time in seconds
     * @return true if attribute contains substring, false otherwise
     */
    public boolean isAttributeContains(By locator, String attribute, String substring, int timeout) {
        return isAttributeContains(locator, attribute, substring, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if the element's attribute contains the specified substring with default timeout and polling time.
     * @param locator Element locator
     * @param attribute Attribute name
     * @param substring Substring to check
     * @return true if attribute contains substring, false otherwise
     */
    public boolean isAttributeContains(By locator, String attribute, String substring) {
        return isAttributeContains(locator, attribute, substring, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }
    /**
     * Checks if the element's text exactly matches the expected text.
     * @param locator Element locator
     * @param expected Expected text
     * @param timeout Maximum wait time in seconds
     * @param pollingEvery Polling interval in milliseconds
     * @return true if text matches exactly, false otherwise
     */
    public boolean isTextEqual(By locator, String expected, int timeout, int pollingEvery) {
        requireLocator(locator);
        Reporter.log("Text equal '" + expected + "' check: " + locator, LogLevel.INFO_BLUE);
        return performAndGetOrDefault(locator, timeout, pollingEvery,
                el -> java.util.Objects.equals(expected, el.getText()), false);
    }

    /**
     * Checks if the element's text exactly matches the expected text with specified timeout.
     * @param locator Element locator
     * @param expected Expected text
     * @param timeout Maximum wait time in seconds
     * @return true if text matches exactly, false otherwise
     */
    public boolean isTextEqual(By locator, String expected, int timeout) {
        return isTextEqual(locator, expected, timeout, WaitManager.getDefaultPollingTime());
    }

    /**
     * Checks if the element's text exactly matches the expected text with default timeout and polling time.
     * @param locator Element locator
     * @param expected Expected text
     * @return true if text matches exactly, false otherwise
     */
    public boolean isTextEqual(By locator, String expected) {
        return isTextEqual(locator, expected, WaitManager.getDefaultTimeout(), WaitManager.getDefaultPollingTime());
    }

    private static final String NATIVE_SELECTABLE_JS = Ellithium.core.ai.internal.BrowserScripts.SELECTABLE_CONTROL_JS;

    private static final String ENABLABLE_JS = Ellithium.core.ai.internal.BrowserScripts.ENABLABLE_CONTROL_JS;

    /** The control whose enabled state isEnabled() reports (a wrapper resolves to its single control), or null when there is none. */
    private WebElement enablableControl(WebElement el) {
        try {
            Object r = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(ENABLABLE_JS, el);
            return r instanceof WebElement w ? w : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The native control (option, checkbox, radio) whose selection state isSelected() reports, or null when there is none. */
    private WebElement nativeSelectable(WebElement el) {
        try {
            Object r = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(NATIVE_SELECTABLE_JS, el);
            return r instanceof WebElement w ? w : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}

package Ellithium.core.execution.listener;
import Ellithium.Utilities.ai.LLMProvider;
import Ellithium.core.ai.generators.LiveContextGenerator;
import Ellithium.core.ai.models.RecordedInteraction;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.*;

import java.net.URL;
import java.time.Duration;
import java.util.*;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.interactions.Sequence;
import org.openqa.selenium.support.events.WebDriverListener;
public class seleniumListener implements WebDriverListener {

    private static final ThreadLocal<Boolean> RECORDING = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<WebDriver> RECORDING_DRIVER = new ThreadLocal<>();
    private static final ThreadLocal<List<RecordedInteraction>> RECORDED =
            ThreadLocal.withInitial(ArrayList::new);
    private static final Map<WebElement, String> ELEMENT_LOCATORS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<String> LAST_LOCATOR = ThreadLocal.withInitial(() -> "");

    private static final String TOOLBAR_INJECT_SCRIPT =
            "(function() {"
            + "  if (document.getElementById('ellithium-recorder-toolbar')) return;"
            + "  var bar = document.createElement('div');"
            + "  bar.id = 'ellithium-recorder-toolbar';"
            + "  bar.style.cssText = 'position:fixed;top:10px;right:10px;z-index:2147483647;'"
            + "    + 'background:rgba(20,20,20,0.92);color:#fff;padding:8px 16px;border-radius:8px;'"
            + "    + 'font-family:system-ui,sans-serif;font-size:13px;display:flex;align-items:center;'"
            + "    + 'gap:8px;box-shadow:0 4px 12px rgba(0,0,0,0.4);backdrop-filter:blur(8px);';"
            + "  bar.innerHTML = '<span style=\"width:10px;height:10px;background:#ff3b30;border-radius:50%;'"
            + "    + 'display:inline-block;animation:pulse 1.2s infinite\"></span>'"
            + "    + '<span>Ellithium Recording</span>'"
            + "    + '<span id=\"ellithium-rec-count\" style=\"background:#333;padding:2px 8px;'"
            + "    + 'border-radius:4px;font-weight:bold;\">0</span>';"
            + "  var style = document.createElement('style');"
            + "  style.textContent = '@keyframes pulse{0%,100%{opacity:1}50%{opacity:0.3}}';"
            + "  document.head.appendChild(style);"
            + "  document.body.appendChild(bar);"
            + "})();";

    private static final String TOOLBAR_UPDATE_SCRIPT =
            "var c=document.getElementById('ellithium-rec-count');if(c)c.textContent=arguments[0];";

    private static final String TOOLBAR_REMOVE_SCRIPT =
            "var b=document.getElementById('ellithium-recorder-toolbar');if(b)b.remove();";

    /**
     * Starts capturing user-driven WebDriver interactions for Playwright-style codegen.
     * State is per-thread so parallel tests can record independently.
     */
    public static void startRecording(WebDriver driver) {
        RECORDED.get().clear();
        RECORDING_DRIVER.set(driver);
        RECORDING.set(true);
        injectRecordingToolbar(driver);
        Reporter.logSubStep("seleniumListener: Recording started", LogLevel.INFO_YELLOW);
    }

    /** Stops capturing, removes the toolbar, returns the captured interactions. */
    public static List<RecordedInteraction> stopRecording() {
        RECORDING.remove();
        removeRecordingToolbar();
        List<RecordedInteraction> snapshot = new ArrayList<>(RECORDED.get());
        RECORDING_DRIVER.remove();
        RECORDED.remove();
        Reporter.logSubStep("seleniumListener: Recording stopped — " + snapshot.size() + " interactions captured",
                LogLevel.INFO_GREEN);
        return snapshot;
    }

    /** Hands the recorded interactions to the codegen pipeline. */
    public static void generateCode(LLMProvider llmProvider) {
        List<RecordedInteraction> recorded = RECORDED.get();
        if (recorded.isEmpty()) {
            Reporter.logSubStep("seleniumListener: No interactions recorded — nothing to generate", LogLevel.WARN);
            return;
        }
        WebDriver driver = RECORDING_DRIVER.get();
        if (driver == null) {
            Reporter.logSubStep("seleniumListener: generateCode called with no active driver", LogLevel.WARN);
            return;
        }
        LiveContextGenerator.generateFromRecording(driver, llmProvider, new ArrayList<>(recorded));
    }

    public static List<RecordedInteraction> getInteractions() { return new ArrayList<>(RECORDED.get()); }
    public static boolean isRecording() { return RECORDING.get(); }

    private static void injectRecordingToolbar(WebDriver driver) {
        try {
            if (driver instanceof JavascriptExecutor js) js.executeScript(TOOLBAR_INJECT_SCRIPT);
        } catch (Exception e) {
            Reporter.logSubStep("seleniumListener: Toolbar inject failed (non-fatal): " + e.getMessage(), LogLevel.DEBUG);
        }
    }

    private static void updateRecordingToolbar() {
        try {
            WebDriver d = RECORDING_DRIVER.get();
            if (d instanceof JavascriptExecutor js) {
                js.executeScript(TOOLBAR_UPDATE_SCRIPT, String.valueOf(RECORDED.get().size()));
            }
        } catch (Exception ignored) {}
    }

    private static void removeRecordingToolbar() {
        try {
            WebDriver d = RECORDING_DRIVER.get();
            if (d instanceof JavascriptExecutor js) js.executeScript(TOOLBAR_REMOVE_SCRIPT);
        } catch (Exception ignored) {}
    }

    private static String reconstructLocatorExpression(WebElement element) {
        try {
            String id = element.getAttribute("id");
            if (id != null && !id.isBlank()) return "By.id(\"" + id + "\")";
            String name = element.getAttribute("name");
            if (name != null && !name.isBlank()) return "By.name(\"" + name + "\")";
            String testId = element.getAttribute("data-testid");
            if (testId != null && !testId.isBlank()) return "By.cssSelector(\"[data-testid='" + testId + "']\")";
            String cssClass = element.getAttribute("class");
            String tag = element.getTagName();
            if (cssClass != null && !cssClass.isBlank() && tag != null) {
                String firstClass = cssClass.trim().split("\\s+")[0];
                return "By.cssSelector(\"" + tag + "." + firstClass + "\")";
            }
            return "By.tagName(\"" + (tag != null ? tag : "unknown") + "\")";
        } catch (Exception e) {
            return "By.tagName(\"unknown\")";
        }
    }

    private static String recordedElementName(WebElement element) {
        try {
            String ariaLabel = element.getAttribute("aria-label");
            if (ariaLabel != null && !ariaLabel.isBlank()) return ariaLabel.trim();
            String placeholder = element.getAttribute("placeholder");
            if (placeholder != null && !placeholder.isBlank()) return placeholder.trim();
            String text = element.getText();
            if (text != null && !text.isBlank() && text.length() <= 50) return text.trim();
            String title = element.getAttribute("title");
            if (title != null && !title.isBlank()) return title.trim();
            return element.getAttribute("id");
        } catch (Exception e) {
            return null;
        }
    }

    private static String recordedTag(WebElement element) {
        try { return element.getTagName(); } catch (Exception e) { return "unknown"; }
    }

    /**
     * Thread-local flag to suppress logging during internal AI operations
     * (e.g., ElementFingerprint capture reads 13+ attributes per element).
     * Set to true via {@link #suppressLogging()} and reset via {@link #resumeLogging()}.
     */
    /** Suppress listener logging on the current thread (reentrant — pair every call with resumeLogging()). */
    public static void suppressLogging() { ListenerLogSuppression.suppress(); }

    /** Resume listener logging on the current thread (decrements the suppression depth). */
    public static void resumeLogging() { ListenerLogSuppression.resume(); }

    /** Returns true if logging is currently suppressed. */
    private static boolean isSuppressed() { return ListenerLogSuppression.isSuppressed(); }

    private static final ThreadLocal<StateEvaluation> LAST_STATE_EVAL = new ThreadLocal<>();
    private record StateEvaluation(String op, int elementHash, Object result, long timestamp) {}

    private static boolean shouldSuppressRepeatedState(String op, WebElement element, Object result) {
        if (element == null) return false;
        long now = System.currentTimeMillis();
        int hash = System.identityHashCode(element);
        StateEvaluation last = LAST_STATE_EVAL.get();
        if (last != null && last.op().equals(op) && last.elementHash() == hash
                && Objects.equals(last.result(), result) && (now - last.timestamp() < 5000)) {
            return true;
        }
        LAST_STATE_EVAL.set(new StateEvaluation(op, hash, result, now));
        return false;
    }

    // Recorded by the generic beforeAnyXCall hooks below and consumed by the matching afterXxx
    // method so each step's reported duration is the real elapsed time of that WebDriver call.
    private static final ThreadLocal<Long> OP_START = new ThreadLocal<>();

    private static long takeStart() {
        Long s = OP_START.get();
        OP_START.remove();
        return s != null ? s : System.currentTimeMillis();
    }

    @Override public void beforeAnyWebDriverCall(WebDriver driver, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyWebElementCall(WebElement element, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyNavigationCall(WebDriver.Navigation navigation, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyAlertCall(Alert alert, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyOptionsCall(WebDriver.Options options, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyTimeoutsCall(WebDriver.Timeouts timeouts, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyWindowCall(WebDriver.Window window, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }
    @Override public void beforeAnyTargetLocatorCall(WebDriver.TargetLocator targetLocator, java.lang.reflect.Method method, Object[] args) {
        OP_START.set(System.currentTimeMillis());
    }

    // Safety net: clears OP_START even when the specific afterXxx hook is suppressed/skipped and
    // never calls takeStart() itself, so a later unrelated call can never consume a stale start time.
    @Override public void afterAnyWebDriverCall(WebDriver driver, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyWebElementCall(WebElement element, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyNavigationCall(WebDriver.Navigation navigation, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyAlertCall(Alert alert, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyOptionsCall(WebDriver.Options options, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyTimeoutsCall(WebDriver.Timeouts timeouts, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyWindowCall(WebDriver.Window window, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }
    @Override public void afterAnyTargetLocatorCall(WebDriver.TargetLocator targetLocator, java.lang.reflect.Method method, Object[] args, Object result) {
        OP_START.remove();
    }

    @Override
    public void beforeFindElement(WebDriver driver, By locator) {
        if (isSuppressed()) return;
        if (locator != null) LAST_LOCATOR.set(locator.toString());
    }

    @Override
    public void afterFindElement(WebDriver driver, By locator, WebElement result) {
        if (isSuppressed()) return;
        if (locator != null) {
            String loc = locator.toString();
            LAST_LOCATOR.set(loc);
            if (result != null) {
                ELEMENT_LOCATORS.put(result, loc);
                if (result instanceof WrapsElement wraps) {
                    try {
                        WebElement unwrapped = wraps.getWrappedElement();
                        if (unwrapped != null) ELEMENT_LOCATORS.put(unwrapped, loc);
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    @Override
    public void beforeFindElements(WebDriver driver, By locator) {
        if (isSuppressed()) return;
        if (locator != null) LAST_LOCATOR.set(locator.toString());
    }

    @Override
    public void afterFindElements(WebDriver driver, By locator, List<WebElement> result) {
        if (isSuppressed()) return;
        if (locator != null) {
            String loc = locator.toString();
            LAST_LOCATOR.set(loc);
            if (result != null) {
                for (WebElement el : result) {
                    if (el != null) {
                        ELEMENT_LOCATORS.put(el, loc);
                        if (el instanceof WrapsElement wraps) {
                            try {
                                WebElement unwrapped = wraps.getWrappedElement();
                                if (unwrapped != null) ELEMENT_LOCATORS.put(unwrapped, loc);
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        }
    }

    @Override
    public void beforeFindElement(WebElement element, By locator) {
        if (isSuppressed()) return;
        if (locator != null) LAST_LOCATOR.set(locator.toString());
    }

    @Override
    public void afterFindElement(WebElement element, By locator, WebElement result) {
        if (isSuppressed()) return;
        if (locator != null) {
            String loc = locator.toString();
            LAST_LOCATOR.set(loc);
            if (result != null) {
                ELEMENT_LOCATORS.put(result, loc);
                if (result instanceof WrapsElement wraps) {
                    try {
                        WebElement unwrapped = wraps.getWrappedElement();
                        if (unwrapped != null) ELEMENT_LOCATORS.put(unwrapped, loc);
                    } catch (Exception ignored) {}
                }
            }
        }
    }

    @Override
    public void beforeFindElements(WebElement element, By locator) {
        if (isSuppressed()) return;
        if (locator != null) LAST_LOCATOR.set(locator.toString());
    }

    @Override
    public void afterFindElements(WebElement element, By locator, List<WebElement> result) {
        if (isSuppressed()) return;
        if (locator != null) {
            String loc = locator.toString();
            LAST_LOCATOR.set(loc);
            if (result != null) {
                for (WebElement el : result) {
                    if (el != null) {
                        ELEMENT_LOCATORS.put(el, loc);
                        if (el instanceof WrapsElement wraps) {
                            try {
                                WebElement unwrapped = wraps.getWrappedElement();
                                if (unwrapped != null) ELEMENT_LOCATORS.put(unwrapped, loc);
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        }
    }

    private static boolean shouldRecordExecutionTrace() {
        return Ellithium.core.ai.config.AIConfigLoader.isTier3Enabled()
                && Ellithium.core.ai.config.AIConfigLoader.isTier3ExecutionTraceIncluded();
    }

    @Override
    public void afterSendKeys(WebElement element, CharSequence... keysToSend) {
        if (isSuppressed()) return;
        String sentData = buildSentDataString(keysToSend);
        if (shouldRecordExecutionTrace()) {
            String sendLoc = (element != null)
                    ? ELEMENT_LOCATORS.getOrDefault(element, LAST_LOCATOR.get())
                    : LAST_LOCATOR.get();
            Ellithium.core.ai.dom.ExecutionTraceBuffer.recordFromListener("sendKeys", sendLoc, sentData);
        }
        // a password field's value never reaches the report
        String shown = isPasswordField(element, nameOf(element)) ? "*".repeat(Math.min(8, sentData.length())) : sentData;
        Reporter.logSubStep("Sent Data: \"" + shown + "\" into " + nameOf(element) + ".", LogLevel.INFO_BLUE, "", takeStart());
        if (RECORDING.get()) {
            RECORDED.get().add(new RecordedInteraction("sendData", reconstructLocatorExpression(element),
                    sentData, recordedElementName(element), recordedTag(element)));
            updateRecordingToolbar();
        }
    }

    private String buildSentDataString(CharSequence... keysToSend) {
        StringBuilder stringBuilder = new StringBuilder();
        for (CharSequence charSequence : keysToSend) {
            if (charSequence instanceof Keys) {
                stringBuilder.append(getKeyName((Keys) charSequence));
            } else {
                stringBuilder.append(charSequence);
            }
        }
        return stringBuilder.toString();
    }
   @Override
   public void afterGet(WebDriver driver, String url) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Navigating to URL: ", LogLevel.INFO_BLUE, Ellithium.core.ai.security.PIIBoundary.redactUrl(url), takeStart());
   }
   @Override
    public void afterGetCurrentUrl(WebDriver driver, String url) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Current URL retrieved: " + url, LogLevel.DEBUG, "", takeStart());
    }
    @Override
    public void afterDefaultContent(WebDriver.TargetLocator targetLocator, WebDriver driver) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Switched Back To Default Content From Frame" , LogLevel.INFO_BLUE, "", takeStart());
    }
   @Override
   public void afterGetTitle(WebDriver driver, String title) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Page title retrieved: " + title, LogLevel.DEBUG, "", takeStart());
   }
   @Override
    public void afterGetPageSource(WebDriver driver, String source) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Page source retrieved", LogLevel.DEBUG, "", takeStart());
    }
   @Override
   public void afterClose(WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("WebDriver closed", LogLevel.INFO_BLUE, "", takeStart());
   }

   /**
    * Elements already known to be password inputs (WebElement equality is the remote element id). Only "is a password" is remembered: a
    * field whose type switches from text to password must still be masked, so "not a password" is read again on every call. Entries are
    * weak, so a hit needs the same element object to still be alive (a re-found element is a new object): the dependable saving is the
    * sensitive-name short-circuit below, not this set.
    */
   private static final java.util.Set<WebElement> PASSWORD_FIELDS =
           java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

   /**
    * Whether typed text into this element must be masked in the report: no round trip when the locator / element name names a secret
    * field (password, PIN, token, OTP, ...) or the element is already known to be a password input; otherwise one attribute read.
    */
   /**
    * An attribute value as the local report shows it, secrets only (as getText): a password field's value or a secret-named attribute
    * is masked, credentials and secret URL parameters inside any value are redacted; personal test data is shown as it is.
    */
   static String reportedAttribute(WebElement element, String elementName, String attribute, String value) {
       boolean secret = ("value".equalsIgnoreCase(attribute) && isPasswordField(element, elementName))
               || Ellithium.core.ai.security.PIIBoundary.isSensitiveFieldName(attribute);
       return secret ? "********" : Ellithium.core.ai.security.PIIBoundary.redactSecrets(value);
   }

   static boolean isPasswordField(WebElement element, String name) {
       if (element == null) return false;
       if (Ellithium.core.ai.security.PIIBoundary.isSensitiveFieldName(name)) return true;
       if (PASSWORD_FIELDS.contains(element)) return true;
       boolean password;
       suppressLogging();
       try {
           password = "password".equalsIgnoreCase(element.getDomAttribute("type"));
       } catch (RuntimeException e) {
           return false;
       } finally {
           resumeLogging();
       }
       if (password) PASSWORD_FIELDS.add(element);
       return password;
   }

   @Override
   public void afterQuit(WebDriver driver) {
       LAST_LOCATOR.remove();
       LAST_STATE_EVAL.remove();
       OP_START.remove();
       if (!RECORDING.get()) {           // an active recording keeps its steps until it is stopped
           RECORDING.remove();
           RECORDED.remove();
           RECORDING_DRIVER.remove();
       }
       Ellithium.core.ai.dom.ExecutionTraceBuffer.clear();
       if (isSuppressed()) return;
       Reporter.logSubStep("WebDriver quit", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetWindowHandles(WebDriver driver, Set<String> result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window handles retrieved: " + result, LogLevel.DEBUG, "", takeStart());
   }
   @Override
   public void afterGetWindowHandle(WebDriver driver, String result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window handle retrieved: " + result, LogLevel.DEBUG, "", takeStart());
   }
   @Override
    public void afterExecuteScript(WebDriver driver, String script, Object[] args, Object result) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Executed script (" + scriptLen(script) + " chars)", LogLevel.DEBUG, "", takeStart());
    }
   @Override
   public void afterExecuteAsyncScript(WebDriver driver, String script, Object[] args, Object result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Executed async script (" + scriptLen(script) + " chars)", LogLevel.DEBUG, "", takeStart());
   }

   private static int scriptLen(String script) { return script != null ? script.length() : 0; }
   @Override
   public void afterClick(WebElement element) {
       if (isSuppressed()) return;
       if (shouldRecordExecutionTrace()) {
           String clickLoc = (element != null)
                   ? ELEMENT_LOCATORS.getOrDefault(element, LAST_LOCATOR.get())
                   : LAST_LOCATOR.get();
           Ellithium.core.ai.dom.ExecutionTraceBuffer.recordFromListener("click", clickLoc, null);
       }
       Reporter.logSubStep("Clicked on element: " + nameOf(element), LogLevel.INFO_BLUE, "", takeStart());
       if (RECORDING.get()) {
           RECORDED.get().add(new RecordedInteraction("click", reconstructLocatorExpression(element),
                   null, recordedElementName(element), recordedTag(element)));
           updateRecordingToolbar();
       }
   }
   @Override
   public void afterSubmit(WebElement element) {
       if (isSuppressed()) return;
       if (shouldRecordExecutionTrace()) {
           String submitLoc = (element != null)
                   ? ELEMENT_LOCATORS.getOrDefault(element, LAST_LOCATOR.get())
                   : LAST_LOCATOR.get();
           Ellithium.core.ai.dom.ExecutionTraceBuffer.recordFromListener("submit", submitLoc, null);
       }
       Reporter.logSubStep("Submitted element: " + nameOf(element), LogLevel.INFO_BLUE, "", takeStart());
       if (RECORDING.get()) {
           RECORDED.get().add(new RecordedInteraction("submit", reconstructLocatorExpression(element),
                   null, recordedElementName(element), recordedTag(element)));
           updateRecordingToolbar();
       }
   }
    @Override
    public void afterGetTagName(WebElement element, String result) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Tag name retrieved: " + result, LogLevel.DEBUG, "", takeStart());
    }
   @Override
   public void afterGetAttribute(WebElement element, String name, String result) {
       if (isSuppressed()) return;
       String shown = reportedAttribute(element, nameOf(element), name, result);
       Reporter.logSubStep("Attribute \"" + name + "\" retrieved with value: " + shown, LogLevel.DEBUG, "", takeStart());
   }
   @Override
   public void afterIsSelected(WebElement element, boolean result) {
       if (isSuppressed() || shouldSuppressRepeatedState("isSelected", element, result)) return;
       Reporter.logSubStep("Element selected: " + result, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterIsEnabled(WebElement element, boolean result) {
       if (isSuppressed() || shouldSuppressRepeatedState("isEnabled", element, result)) return;
       Reporter.logSubStep("Element enabled: " + result, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterIsDisplayed(WebElement element, boolean result) {
       if (isSuppressed() || shouldSuppressRepeatedState("isDisplayed", element, result)) return;
       Reporter.logSubStep("Element displayed: " + result, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetLocation(WebElement element, Point result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Location retrieved: " + result.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetSize(WebElement element, Dimension result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Size retrieved: " + result.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetCssValue(WebElement element, String propertyName, String result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("CSS value for \"" + propertyName + "\" retrieved: " + result, LogLevel.DEBUG, "", takeStart());
   }

   @Override
   public void afterTo(WebDriver.Navigation navigation, String url) {
       if (isSuppressed()) return;
       if (shouldRecordExecutionTrace()) {
           Ellithium.core.ai.dom.ExecutionTraceBuffer.recordFromListener("navigate", url, null);
       }
       Reporter.logSubStep("Navigated to URL: " + Ellithium.core.ai.security.PIIBoundary.redactUrl(url), LogLevel.INFO_BLUE, "", takeStart());
       if (RECORDING.get()) {
           RECORDED.get().add(new RecordedInteraction("navigate", null, url, null, null));
           updateRecordingToolbar();
       }
   }

   @Override
   public void afterBack(WebDriver.Navigation navigation) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Navigated back", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterForward(WebDriver.Navigation navigation) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Navigated forward", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterRefresh(WebDriver.Navigation navigation) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Page refreshed", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterAccept(Alert alert) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Accepted alert", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterDismiss(Alert alert) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Dismissed alert", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetText(Alert alert, String result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Alert text retrieved: " + Ellithium.core.ai.security.PIIBoundary.redactSecrets(result), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterSendKeys(Alert alert, String text) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Sent keys to alert (" + (text == null ? 0 : text.length()) + " characters)", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterAddCookie(WebDriver.Options options, Cookie cookie) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Added cookie: " + cookie.getName(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterDeleteCookieNamed(WebDriver.Options options, String name) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Deleted cookie by name: " + name, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterDeleteCookie(WebDriver.Options options, Cookie cookie) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Deleted cookie: " + cookie.getName(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterDeleteAllCookies(WebDriver.Options options) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Deleted all cookies", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetCookies(WebDriver.Options options, Set<Cookie> result) {
       if (isSuppressed()) return;
       // cookie values are session secrets: names only
       Reporter.logSubStep("Retrieved cookies: " + (result == null ? "[]"
               : result.stream().map(Cookie::getName).sorted().toList()), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetCookieNamed(WebDriver.Options options, String name, Cookie result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Retrieved cookie by name: " + name + (result == null ? " (absent)" : " (present)"), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterImplicitlyWait(WebDriver.Timeouts timeouts, Duration duration) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Set implicit wait timeout to: " + duration.toMillis(), LogLevel.INFO_BLUE, " mills", takeStart());
   }

   @Override
   public void afterPageLoadTimeout(WebDriver.Timeouts timeouts, Duration duration) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Set page load timeout to: " + duration.toMillis(), LogLevel.INFO_BLUE, " mills", takeStart());
   }

   @Override
   public void afterGetSize(WebDriver.Window window, Dimension result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window size retrieved: " + result.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterSetSize(WebDriver.Window window, Dimension size) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window size set to: " + size.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterGetPosition(WebDriver.Window window, Point result) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window position retrieved: " + result.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterSetPosition(WebDriver.Window window, Point position) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window position set to: " + position.toString(), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterMaximize(WebDriver.Window window) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window maximized", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterFullscreen(WebDriver.Window window) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Window set to fullscreen", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterFrame(WebDriver.TargetLocator targetLocator, int index, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to frame by index: " + index, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterFrame(WebDriver.TargetLocator targetLocator, String nameOrId, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to frame by name or ID: " + nameOrId, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterFrame(WebDriver.TargetLocator targetLocator, WebElement frameElement, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to frame by element: " + nameOf(frameElement), LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterParentFrame(WebDriver.TargetLocator targetLocator, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to parent frame", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterWindow(WebDriver.TargetLocator targetLocator, String nameOrHandle, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to window: " + nameOrHandle, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterNewWindow(WebDriver.TargetLocator targetLocator, WindowType typeHint, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("New window opened with type: " + typeHint, LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void afterActiveElement(WebDriver.TargetLocator targetLocator, WebDriver driver) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Switched to active element", LogLevel.INFO_BLUE, "", takeStart());
   }

   @Override
   public void beforeAlert(WebDriver.TargetLocator targetLocator) {
       if (isSuppressed()) return;
       Reporter.logSubStep("Handling alert", LogLevel.INFO_BLUE);
   }
    @Override
    public void afterClear(WebElement element) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Cleared element: " + nameOf(element), LogLevel.INFO_BLUE, "", takeStart());
    }

    @Override
    public void afterGetText(WebElement element, String result) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Text retrieved: \"" + Ellithium.core.ai.security.PIIBoundary.redactSecrets(result) + "\" from " + nameOf(element), LogLevel.DEBUG, "", takeStart());
    }

    @Override
    public  <X> void afterGetScreenshotAs(WebElement element, OutputType<X> target, X result) {
        if (isSuppressed()) return;
        Ellithium.core.logging.Logger.info("Screenshot taken of element: " + nameOf(element));
    }

    public  <X> void afterGetScreenshotAs(WebDriver driver, OutputType<X> target, X result) {
        if (isSuppressed()) return;
        Ellithium.core.logging.Logger.info("Full page screenshot taken");
    }

    @Override
    public void afterPerform(WebDriver driver, Collection<Sequence> actions) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Actions performed (e.g., drag-drop, hover, etc.)", LogLevel.INFO_BLUE, "", takeStart());
    }

    @Override
    public void afterResetInputState(WebDriver driver) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Input state reset", LogLevel.INFO_BLUE, "", takeStart());
    }

    @Override
    public void afterScriptTimeout(WebDriver.Timeouts timeouts, Duration duration) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Script timeout set to: " + duration.toMillis() + " ms", LogLevel.INFO_BLUE, "", takeStart());
    }

    @Override
    public void afterAlert(WebDriver.TargetLocator targetLocator, Alert alert) {
        if (isSuppressed()) return;
        Reporter.logSubStep("Switched to alert", LogLevel.INFO_BLUE, "", takeStart());
    }

    @Override
    public void afterTo(WebDriver.Navigation navigation, URL url) {
        if (isSuppressed()) return;
        if (shouldRecordExecutionTrace()) {
            Ellithium.core.ai.dom.ExecutionTraceBuffer.recordFromListener(
                    "navigate", url != null ? url.toString() : "", null);
        }
        Reporter.logSubStep("Navigated to URL: " + Ellithium.core.ai.security.PIIBoundary.redactUrl(url != null ? url.toString() : null), LogLevel.INFO_BLUE, "", takeStart());
    }
    static String nameOf(WebElement element) {
        if (element == null) return "";
        try {
            String loc = ELEMENT_LOCATORS.get(element);
            if (loc != null && !loc.isBlank()) return loc;

            if (element instanceof WrapsElement wraps) {
                try {
                    WebElement unwrapped = wraps.getWrappedElement();
                    if (unwrapped != null) {
                        loc = ELEMENT_LOCATORS.get(unwrapped);
                        if (loc != null && !loc.isBlank()) return loc;
                    }
                } catch (Exception ignored) {}
            }

            String str = element.toString();
            if (str != null && str.contains(" -> ")) {
                int idx = str.lastIndexOf(" -> ");
                String extracted = str.substring(idx + 4);
                if (extracted.endsWith("]") || extracted.endsWith("}")) {
                    extracted = extracted.substring(0, extracted.length() - 1).trim();
                }
                if (!extracted.isBlank()) return extracted;
            }

            String last = LAST_LOCATOR.get();
            if (last != null && !last.isBlank()) return last;

            return "";
        } catch (Exception e) {
            return "";
        }
    }
    private static final Map<Keys, String> keyMap;
    static {
        keyMap = Map.ofEntries(
                Map.entry(Keys.ENTER, "ENTER"),
                Map.entry(Keys.TAB, "TAB"),
                Map.entry(Keys.ESCAPE, "ESCAPE"),
                Map.entry(Keys.BACK_SPACE, "BACKSPACE"),
                Map.entry(Keys.SPACE, "SPACE"),
                Map.entry(Keys.ARROW_UP, "UP ARROW"),
                Map.entry(Keys.ARROW_DOWN, "DOWN ARROW"),
                Map.entry(Keys.ARROW_LEFT, "LEFT ARROW"),
                Map.entry(Keys.ARROW_RIGHT, "RIGHT ARROW"),
                Map.entry(Keys.DELETE, "DELETE"),
                Map.entry(Keys.HOME, "HOME"),
                Map.entry(Keys.END, "END"),
                Map.entry(Keys.PAGE_UP, "PAGE UP"),
                Map.entry(Keys.PAGE_DOWN, "PAGE DOWN"),
                Map.entry(Keys.SHIFT, "SHIFT"),
                Map.entry(Keys.CONTROL, "CONTROL"),
                Map.entry(Keys.ALT, "ALT"));
    }
    private static String getKeyName(Keys key) {
        return keyMap.getOrDefault(key, key.toString()); // Efficient lookup
    }
}

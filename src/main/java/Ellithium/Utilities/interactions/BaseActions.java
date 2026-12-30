package Ellithium.Utilities.interactions;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.ai.healing.HealingOrchestrator;
import Ellithium.core.ai.healing.SemanticLocatorResolver.ElementCategory;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.dom.InteractiveElements;
import Ellithium.core.ai.spi.ElementHealingPort;
import org.openqa.selenium.By;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.StaleElementReferenceException;
import org.openqa.selenium.TimeoutException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.FluentWait;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.UnexpectedTagNameException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

class BaseActions<T extends WebDriver> {
    // compiled once (were String.matches / replaceAll / split calls that compile the regex on every call)
    private static final java.util.regex.Pattern WHITESPACE_RUN = java.util.regex.Pattern.compile("\\s+");
    private static final java.util.regex.Pattern ATTRIBUTE_NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9_-]*");
    private static final java.util.regex.Pattern SELECTOR_PUNCTUATION = java.util.regex.Pattern.compile("[.#\\[\\]'\"=>~+*:,()]");


    private static final ElementHealingPort HEALING_PORT = HealingOrchestrator.get();

    /** Last-known match count per multi-element locator (string key), used to bound set-heal. */
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> MULTI_ELEMENT_COUNT =
            new java.util.concurrent.ConcurrentHashMap<>();

    protected final T driver;
    final InteractionRecovery recovery;
    protected BaseActions(T driver) {
        this.driver = Objects.requireNonNull(driver, "driver must not be null");
        this.recovery = new InteractionRecovery(this.driver);
    }
    /**
     * Gets a FluentWait instance with specified timeout and polling interval.
     * @param timeoutInSeconds Maximum wait time in seconds
     * @param pollingEveryInMillis Polling interval in milliseconds
     * @return FluentWait instance
     */
    FluentWait<T> getFluentWaitMillis(long timeoutMillis, int pollingEveryInMillis) {
        return WaitManager.getFluentWaitMillis(driver, timeoutMillis, pollingEveryInMillis);
    }

    FluentWait<T> getFluentWait(int timeoutInSeconds, int pollingEveryInMillis) {
        return WaitManager.getFluentWait(driver, timeoutInSeconds, pollingEveryInMillis);
    }

    protected boolean isNativeMobileContext() {
        return InteractionRecovery.isNativeMobileContext(driver);
    }

    protected void requireJavascriptContext(String operation) {
        if (isNativeMobileContext()) {
            Ellithium.core.reporting.Reporter.log(
                    operation + " requires a web or webview context; not supported in a native mobile context",
                    Ellithium.core.logging.LogLevel.ERROR);
            throw new UnsupportedOperationException(
                    operation + " is not supported in a native mobile (Appium) context");
        }
    }
    /**
     * Maps an {@link ElementCategory} enum to its canonical Ellithium action method name.
     */
    public static String categoryToActionType(ElementCategory category) {
        if (category == null) return "unknown";
        return switch (category) {
            case CLICK  -> "clickOnElement";
            case TYPE   -> "sendData";
            case SELECT -> "selectDropdownByText";
            case READ   -> "getText";
            case CHECK  -> "isElementDisplayed";
            case WAIT   -> "waitForVisibility";
            case ANY    -> "unknown";
        };
    }

    /**
     * Finds a single WebElement with an explicit semantic action category.
     * When self-healing is triggered, this guarantees the AI healer operates with the exact
     * semantic intent (e.g., CLICK, TYPE, SELECT, READ, CHECK, WAIT) without guessing from stack frames.
     *
     * @param locator  Element locator
     * @param category Intended action category
     * @return The found or healed WebElement
     */
    public WebElement findWebElement(By locator, ElementCategory category) {
        return findWebElement(locator, categoryToActionType(category));
    }

    /**
     * Finds a single WebElement with an explicit action method name (e.g. "clickOnElement", "sendData").
     *
     * @param locator            Element locator
     * @param explicitActionType Canonical action name
     * @return The found or healed WebElement
     */
    public WebElement findWebElement(By locator, String explicitActionType) {
        locator = normalizeLocator(locator);
        try {
            WebElement element = driver.findElement(locator);
            BaselineStore.capture(driver, locator, element);
            return element;
        } catch (WebDriverException e) {
            if (recoverContextOrAlert(e, locator)) {
                WebElement recovered = driver.findElement(locator);
                BaselineStore.capture(driver, locator, recovered);
                return recovered;
            }
            if (SeleniumFailurePolicy.isTerminal(e)) throw e;
            WebElement shadowElement = ShadowDomResolver.findElement(driver, locator);
            if (shadowElement != null) {
                BaselineStore.capture(driver, locator, shadowElement);
                return shadowElement;
            }
            // a heal already validated for this locator on this page is reused before a full heal (as the wait and
            // multi-element paths already do); only an unambiguous single hit is accepted, anything else heals afresh
            By cached = HEALING_PORT.getCachedLocator(driver, locator);
            if (cached != null && !cached.equals(locator)) {
                WebElement reused = null;
                try {
                    List<WebElement> hits = driver.findElements(cached);
                    if (hits.size() == 1) reused = hits.get(0);
                    else if (hits.isEmpty()) reused = findCachedInShadow(locator, cached);
                } catch (WebDriverException ignored) {}
                if (reused != null) {
                    ClickEffectMonitor.markHealed(reused, locator, cached);
                    return reused;
                }
            }
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            HealOutcome outcome = CallSiteIntent.heal(HEALING_PORT, buildHealingRequest(locator, stack, explicitActionType));
            if (outcome != null && outcome.element() != null) {
                ClickEffectMonitor.markHealed(outcome.element(), locator, outcome.reconstructedLocator());
                return outcome.element();
            }
            throw e;
        }
    }

    /**
     * Finds a WebElement using the given locator.
     * If the element is not found, and AI Self-Healing is configured, the healer
     * is invoked to attempt to find a corrected locator.
     * Zero overhead on successful runs — the catch block is never entered.
     *
     * @param locator Element locator
     * @return The found WebElement
     */
    public WebElement findWebElement(By locator) {
        return findWebElement(locator, (String) null);
    }

    private HealingRequest buildHealingRequest(By locator, StackTraceElement[] stack, String explicitActionType) {
        StackTraceElement[] cleanStack = Ellithium.core.ai.dom.ActionStackResolver.sanitizeStackTrace(stack);
        String actionType = (explicitActionType != null && !explicitActionType.isBlank())
                ? explicitActionType
                : extractActionFromStack(cleanStack);
        String callerMethod = extractCallerMethodName(cleanStack);
        if ("unknown".equals(actionType) && !"unknown".equals(callerMethod)) {
            String inferred = Ellithium.core.ai.dom.ActionStackResolver.inferActionFromMethodName(callerMethod);
            if (!"unknown".equals(inferred)) {
                actionType = inferred;
            }
        }
        String fieldName    = extractFieldNameFromStack(cleanStack, locator);
        String locatorValue = extractLocatorValue(locator);
        ElementFingerprint baseline = BaselineStore.getBaseline(driver, locator);
        return new HealingRequest(driver, locator, cleanStack, actionType, callerMethod,
                fieldName, locatorValue, baseline);
    }

    private HealingRequest buildHealingRequest(By locator, StackTraceElement[] stack) {
        return buildHealingRequest(locator, stack, null);
    }

    /**
     * Waits for an element to be visible, returning it. 
     * If a TimeoutException or InvalidSelectorException occurs, it falls back to findWebElement()
     * which triggers AI Self-Healing if the element is missing or the locator is invalid.
     */
    WebElement waitForVisibilityAndFindElement(By locator, int timeout, int pollingEvery) {
        return waitForVisibilityAndFindElement(locator, timeout, pollingEvery, AIConfigLoader.isHealOnWaitsEnabled());
    }

    WebElement waitForVisibilityAndFindElement(By locator, int timeout, int pollingEvery, boolean heal) {
        locator = normalizeLocator(locator);
        try {
            return captureOwnHit(locator, getFluentWait(timeout, pollingEvery)
                    .until(ExpectedConditions.visibilityOfElementLocated(locator)));
        } catch (WebDriverException e) {
            if (recoverContextOrAlert(e, locator)) return findWebElement(locator);
            // one immediate shadow probe: the visibility wait above already spent the caller's timeout (waiting the full
            // timeout again here doubled the documented bound); an element that appeared in a shadow root meanwhile is found
            WebElement shadowElement = ShadowDomResolver.findVisibleElement(driver, locator, 0L, pollingEvery);
            if (shadowElement != null) return captureOwnHit(locator, shadowElement);
            if (!heal || SeleniumFailurePolicy.isTerminal(e)) throw e;
            By cached = HEALING_PORT.getCachedLocator(driver, locator);
            if (cached != null && !cached.equals(locator)) {
                try {
                    WebElement healed = getFluentWaitMillis(Math.min(timeout * 1000L, CACHED_HEAL_FALLBACK_TIMEOUT_MS), pollingEvery)
                            .until(ExpectedConditions.visibilityOfElementLocated(cached));
                    ClickEffectMonitor.markHealed(healed, locator, cached);
                    return healed;
                } catch (WebDriverException ignored) {}
                WebElement shadowHealed = findCachedInShadow(locator, cached);
                if (shadowHealed != null) return shadowHealed;
            }
            return findWebElement(locator);
        }
    }

    /**
     * Waits for all elements to be visible, returning them.
     * If a TimeoutException occurs, attempts to heal the locator before querying again.
     */
    List<WebElement> waitForVisibilityAndFindElements(By locator, int timeout, int pollingEvery) {
        return waitForVisibilityAndFindElements(locator, timeout, pollingEvery, AIConfigLoader.isHealOnWaitsEnabled());
    }

    List<WebElement> waitForVisibilityAndFindElements(By locator, int timeout, int pollingEvery, boolean heal) {
        locator = normalizeLocator(locator);
        try {
            getFluentWait(timeout, pollingEvery)
                    .until(ExpectedConditions.visibilityOfAllElementsLocatedBy(locator));
            List<WebElement> els = driver.findElements(locator);
            rememberSetSize(locator, els.size());
            return els;
        } catch (WebDriverException e) {
            if (recoverContextOrAlert(e, locator)) {
                try { return driver.findElements(locator); } catch (WebDriverException ignored) {}
                return new ArrayList<>();
            }
            List<WebElement> shadowHits = ShadowDomResolver.findElements(driver, locator);
            if (!shadowHits.isEmpty()) {
                rememberSetSize(locator, shadowHits.size());
                return shadowHits;
            }
            if (!heal || SeleniumFailurePolicy.isTerminal(e)) throw e;
            List<WebElement> cachedHits = findByCachedHeal(locator);
            if (cachedHits != null) return cachedHits;
            return healElementSet(locator);
        }
    }

    /**
     * Remembers how many elements a multi-element locator matched while healthy, so a later set-heal
     * can prefer the repeating selector whose match count is closest to the original (bounding
     * false positives from an over-broad shared class).
     */
    void rememberSetSize(By locator, int size) {
        if (size > 1) MULTI_ELEMENT_COUNT.put(locator.toString(), size);
    }

    /**
     * Set-aware heal for a broken one→many locator: heals to a single anchor element, then derives
     * a NON-UNIQUE repeating selector (anchor tag + shared class) that matches the whole renamed
     * set, caches that repeating selector (so later multi-element finds reuse the set), and returns
     * all matches. Degrades to the single healed element when no repeating selector can be derived.
     */
    private List<WebElement> healElementSet(By locator) {
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        HealOutcome outcome = CallSiteIntent.heal(HEALING_PORT, buildHealingRequest(locator, stack));
        if (outcome == null || outcome.element() == null) {
            if (outcome != null && outcome.reconstructedLocator() != null) {
                try {
                    List<WebElement> hits = driver.findElements(outcome.reconstructedLocator());
                    if (!hits.isEmpty()) return hits;
                } catch (WebDriverException ignored) {}
            }
            return new ArrayList<>();
        }
        By setSelector = deriveSetSelector(outcome.element(), locator);
        if (setSelector != null) {
            try {
                List<WebElement> set = driver.findElements(setSelector);
                if (set.size() > 1) {
                    Ellithium.core.ai.healing.AISelfHealer.overrideHealedLocator(
                            driver, locator, setSelector, outcome.score(), null);
                    Ellithium.core.reporting.Reporter.log(
                            "[HEAL] Multi-element locator healed to repeating selector " + setSelector
                            + " (" + set.size() + " elements) for " + locator,
                            Ellithium.core.logging.LogLevel.INFO_GREEN);
                    return set;
                }
            } catch (WebDriverException ignored) {}
        }
        Ellithium.core.reporting.Reporter.log(
                "[HEAL] Multi-element locator " + locator + " healed to a single element — no "
                + "repeating selector found; returning 1 of N", Ellithium.core.logging.LogLevel.WARN);
        return new ArrayList<>(java.util.List.of(outcome.element()));
    }

    /**
     * Derives a repeating CSS selector ({@code tag.class}) from a healed anchor element that matches
     * the renamed sibling set. Among the anchor's classes, prefers the one whose same-tag match
     * count is closest to the locator's last-known set size (or the largest same-tag set when no
     * size was recorded). Returns {@code null} when no class yields more than one same-tag match.
     */
    By deriveSetSelector(WebElement anchor, By originalLocator) {
        try {
            String tag = anchor.getTagName();
            if (tag == null || tag.isBlank()) return null;
            String classAttr = anchor.getDomAttribute("class");
            boolean hasClass = classAttr != null && !classAttr.isBlank();
            String tagLc = tag.toLowerCase(java.util.Locale.ROOT);

            // Candidate classes that form a repeating set. The selector "tag.class" already
            // constrains the element type, so every match is the same tag — the match count IS
            // the same-tag count (no per-element getTagName round-trips needed).
            java.util.Map<String, By> repeating = new java.util.LinkedHashMap<>();
            java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
            for (String cls : hasClass ? WHITESPACE_RUN.split(classAttr.trim()) : new String[0]) {
                if (!isCssSafeClass(cls)) continue;
                By candidate = By.cssSelector(tagLc + "." + cls);
                int count;
                try {
                    count = driver.findElements(candidate).size();
                } catch (WebDriverException e) {
                    continue;
                }
                if (count > 1) { repeating.put(cls, candidate); counts.put(cls, count); }
            }
            // Zero-config attribute candidates from the same AttrBag the healers use: for every non-noise attribute of the
            // anchor, "tag[key='value']" when the shared value repeats, else the key-presence selector "tag[key]" (e.g. a
            // per-item data-price-id whose value differs). The candidate whose cardinality is closest to the remembered set
            // size is preferred inside each key; keys then compete with classes on semantic similarity below.
            Integer expectedSize = MULTI_ELEMENT_COUNT.get(originalLocator.toString());
            for (java.util.Map.Entry<String, String> be : liveAttrBag(anchor).entries().entrySet()) {
                String key = be.getKey();
                if ("id".equals(key) || !ATTRIBUTE_NAME.matcher(key).matches()) continue;
                By presence = By.cssSelector(tagLc + "[" + key + "]");
                By equal = By.cssSelector(tagLc + "[" + key + "='" + be.getValue().replace("\\", "\\\\").replace("'", "\\'") + "']");
                int presenceCount, equalCount;
                try {
                    presenceCount = driver.findElements(presence).size();
                    equalCount = driver.findElements(equal).size();
                } catch (WebDriverException e) {
                    continue;
                }
                boolean useEqual = equalCount > 1 && (expectedSize == null
                        || Math.abs(equalCount - expectedSize) <= Math.abs(presenceCount - expectedSize));
                int count = useEqual ? equalCount : presenceCount;
                if (count > 1) {
                    String label = key + (useEqual ? " " + be.getValue() : "");
                    repeating.put(label, useEqual ? equal : presence);
                    counts.put(label, count);
                }
            }
            if (repeating.isEmpty()) return null;
            if (repeating.size() == 1) return repeating.values().iterator().next();


            // Multiple repeating classes — pick the one whose name is most semantically related to
            // the original locator's intent, reusing Tier 2's strategy (embedding cosine, else
            // token-Jaccard). This prefers a renamed semantic class (e.g. "product-price" for ".price")
            // over a broad utility class (e.g. "col-md-3") even when the utility class matches more.
            String chosen = Ellithium.core.ai.healing.EnsembleHealer.mostSemanticallySimilar(
                    intentQuery(originalLocator), new java.util.ArrayList<>(repeating.keySet()));
            if (chosen == null) {
                Integer expected = MULTI_ELEMENT_COUNT.get(originalLocator.toString());
                int bestScore = Integer.MIN_VALUE;
                for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
                    int score = (expected != null) ? -Math.abs(e.getValue() - expected) : e.getValue();
                    if (score > bestScore) { bestScore = score; chosen = e.getKey(); }
                }
            }
            return repeating.get(chosen);
        } catch (WebDriverException e) {
            return null;
        }
    }

    /** Every attribute of {@code el} (one JS call) as a noise-filtered {@link Ellithium.core.ai.models.AttrBag}. */
    private Ellithium.core.ai.models.AttrBag liveAttrBag(WebElement el) {
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js)) return Ellithium.core.ai.models.AttrBag.EMPTY;
        try {
            Object r = js.executeScript("var m={},at=arguments[0].attributes;for(var i=0;i<at.length&&i<24;i++){m[at[i].name.toLowerCase()]=at[i].value;}return m;", el);
            return r instanceof java.util.Map<?, ?> m ? Ellithium.core.ai.models.AttrBag.of(m) : Ellithium.core.ai.models.AttrBag.EMPTY;
        } catch (RuntimeException e) {
            return Ellithium.core.ai.models.AttrBag.EMPTY;
        }
    }

    /**
     * Builds the semantic intent string for a (broken) locator the same way the Tier 2/3 query is
     * derived — strip the {@code By.<strategy>:} prefix and CSS/locator punctuation, then deCamelCase
     * — so "By.cssSelector: .price" → "price" and "By.id: userName" → "user name".
     */
    private static String intentQuery(By locator) {
        String s = locator.toString();
        int colon = s.indexOf(':');
        String value = (colon >= 0 && colon < s.length() - 1) ? s.substring(colon + 1) : s;
        return Ellithium.core.ai.scoring.SemanticQueryBuilder.deCamelCase(
                SELECTOR_PUNCTUATION.matcher(value).replaceAll(" "));
    }

    private static boolean isCssSafeClass(String token) {
        if (token == null || token.isEmpty() || Character.isDigit(token.charAt(0))) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '-' || c == '_')) return false;
        }
        return true;
    }

    /**
     * Queries a previously cached healed locator (if any, and different from {@code locator}).
     * Returns the non-empty hits, or {@code null} when there is no usable cached heal — so the
     * caller falls through to a full heal. The user's own locator is always tried before this.
     */
    private List<WebElement> findByCachedHeal(By locator) {
        By cached = HEALING_PORT.getCachedLocator(driver, locator);
        if (cached == null || cached.equals(locator)) return null;
        try {
            List<WebElement> hits = driver.findElements(cached);
            if (!hits.isEmpty()) return hits;
        } catch (WebDriverException ignored) {}
        WebElement shadowHealed = findCachedInShadow(locator, cached);
        return shadowHealed != null ? List.of(shadowHealed) : null;
    }

    /**
     * A cached healed locator for an element inside a shadow root does not resolve through
     * {@code driver.findElements}; resolve it through the shadow resolver instead (single lookup,
     * no wait), so a shadow-DOM heal is reused instead of healed again on every call.
     */
    private WebElement findCachedInShadow(By locator, By cached) {
        try {
            WebElement el = ShadowDomResolver.findElement(driver, cached);
            if (el != null) ClickEffectMonitor.markHealed(el, locator, cached);
            return el;
        } catch (WebDriverException ignored) {
            return null;
        }
    }

    /**
     * Finds all WebElements matching the given locator with an explicit action category.
     *
     * @param locator  Element locator
     * @param category Intended action category
     * @return List of found WebElements
     */
    public List<WebElement> findWebElements(By locator, ElementCategory category) {
        return findWebElements(locator, categoryToActionType(category));
    }

    /**
     * Finds all WebElements matching the given locator with an explicit action type name.
     *
     * @param locator            Element locator
     * @param explicitActionType Canonical action name
     * @return List of found WebElements
     */
    public List<WebElement> findWebElements(By locator, String explicitActionType) {
        locator = normalizeLocator(locator);
        try {
            List<WebElement> hits = driver.findElements(locator);
            if (!hits.isEmpty()) return hits;
            List<WebElement> shadowHits = ShadowDomResolver.findElements(driver, locator);
            if (!shadowHits.isEmpty()) return shadowHits;
            List<WebElement> cachedHits = findByCachedHeal(locator);
            return cachedHits != null ? cachedHits : hits;
        } catch (WebDriverException e) {
            if (recoverContextOrAlert(e, locator)) {
                try { return driver.findElements(locator); } catch (WebDriverException ignored) {}
                return new ArrayList<>();
            }
            if (SeleniumFailurePolicy.isTerminal(e)) throw e;
            List<WebElement> shadowHits = ShadowDomResolver.findElements(driver, locator);
            if (!shadowHits.isEmpty()) return shadowHits;
            List<WebElement> cachedHits = findByCachedHeal(locator);
            if (cachedHits != null) return cachedHits;
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            HealOutcome outcome = CallSiteIntent.heal(HEALING_PORT, buildHealingRequest(locator, stack, explicitActionType));
            if (outcome != null && outcome.reconstructedLocator() != null) {
                try {
                    return driver.findElements(outcome.reconstructedLocator());
                } catch (WebDriverException ignored) {}
            }
            return new ArrayList<>();
        }
    }

    /**
     * Finds all WebElements matching the given locator. The user's locator is queried first; a
     * cached heal is consulted as a fallback. {@code findElements} returns an empty list (it does
     * NOT throw) for a no-match locator, so a zero-match result also falls back to a cached heal —
     * this is what lets a multi-element method reuse the heal produced by its visibility gate.
     * @param locator Element locator
     * @return List of found WebElements
     */
    public List<WebElement> findWebElements(By locator) {
        return findWebElements(locator, (String) null);
    }

    /**
     * Safely iterates over elements using a consumer function.
     * Re-locates elements on each iteration to prevent stale element exceptions.
     * Handles dynamic list size changes gracefully.
     * 
     * @param locator Element locator
     * @param action Consumer function to apply to each element
     */
    void forEachElementSafely(By locator, Consumer<WebElement> action) {
        int currentIndex = 0;
        int consecutiveFailures = 0;
        final int maxConsecutiveFailures = 3;

        while (true) {
            List<WebElement> currentElements = findWebElements(locator);
            if (currentIndex >= currentElements.size()) {
                break;
            }

            WebElement current = currentElements.get(currentIndex);
            try {
                action.accept(current);
                currentIndex++;
                consecutiveFailures = 0;
            } catch (WebDriverException e) {
                recoverInListOrRethrow(e, current, locator);
                consecutiveFailures++;
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    if (InteractiveElements.isPlainClick(extractActionFromStack(Thread.currentThread().getStackTrace()))
                            && recovery.jsClick(current)) {
                        Ellithium.core.reporting.Reporter.log(
                                "[RECOVER] JS-clicked element at index " + currentIndex
                                + " after native click was blocked for: " + locator,
                                Ellithium.core.logging.LogLevel.INFO_YELLOW);
                    } else {
                        Ellithium.core.reporting.Reporter.log(
                                "[RECOVER] Skipping element at index " + currentIndex + " after "
                                + maxConsecutiveFailures + " interaction failures for: " + locator,
                                Ellithium.core.logging.LogLevel.WARN);
                    }
                    currentIndex++;
                    consecutiveFailures = 0;
                }
            } catch (IndexOutOfBoundsException e) {
                break;
            }
        }
    }

    /**
     * Safely maps elements to a result list using a function.
     * Re-locates elements on each iteration to prevent stale element exceptions.
     * Handles dynamic list size changes gracefully.
     * 
     * @param <R> The type of result
     * @param locator Element locator
     * @param mapper Function to transform each element to a result
     * @return List of results from applying the mapper function
     */
    <R> List<R> mapElementsSafely(By locator, Function<WebElement, R> mapper) {
        List<R> results = new ArrayList<>();
        int currentIndex = 0;
        int consecutiveFailures = 0;
        final int maxConsecutiveFailures = 3;

        while (true) {
            List<WebElement> currentElements = findWebElements(locator);
            if (currentIndex >= currentElements.size()) {
                break;
            }

            WebElement current = currentElements.get(currentIndex);
            try {
                results.add(mapper.apply(current));
                currentIndex++;
                consecutiveFailures = 0;
            } catch (WebDriverException e) {
                recoverInListOrRethrow(e, current, locator);
                consecutiveFailures++;
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    Ellithium.core.reporting.Reporter.log(
                            "[RECOVER] Skipping element at index " + currentIndex + " after "
                            + maxConsecutiveFailures + " interaction failures for: " + locator,
                            Ellithium.core.logging.LogLevel.WARN);
                    currentIndex++;
                    consecutiveFailures = 0;
                }
            } catch (IndexOutOfBoundsException e) {
                break;
            }
        }
        return results;
    }

    /**
     * Safely retrieves an element by index with bounds checking.
     * Re-queries the element list to prevent stale element exceptions.
     * 
     * @param locator Element locator
     * @param index Zero-based index of the element
     * @return The WebElement at the specified index
     * @throws IndexOutOfBoundsException if index is out of bounds
     */
    WebElement findElementByIndexSafely(By locator, int index) {
        List<WebElement> elements = findWebElements(locator);
        if (index < 0 || index >= elements.size()) {
            throw new IndexOutOfBoundsException("Index " + index + " is out of bounds for list of size " + elements.size());
        }
        return elements.get(index);
    }

    /**
     * Gets the current count of elements matching the locator.
     * Re-queries each time to get the most up-to-date count.
     * 
     * @param locator Element locator
     * @return Current number of elements matching the locator
     */
    int getElementCount(By locator) {
        return findWebElements(locator).size();
    }

    /**
     * Safely maps Select dropdown options to a result list using a function.
     * Re-creates the Select object and re-queries options on each iteration
     * to prevent stale element exceptions. Handles dynamic list size changes gracefully.
     * 
     * @param <R> The type of result
     * @param locator Dropdown element locator
     * @param mapper Function to transform each option element to a result
     * @return List of results from applying the mapper function
     */
    <R> List<R> mapSelectOptionsSafely(By locator, Function<WebElement, R> mapper) {
        // returns values only: a dropdown healed in another frame is read there, then the caller is back in its own frame
        return inActionScope(() -> mapSelectOptionsInFrame(locator, mapper));
    }

    private <R> List<R> mapSelectOptionsInFrame(By locator, Function<WebElement, R> mapper) {
        List<R> results = new ArrayList<>();
        int consecutiveFailures = 0;
        final int maxConsecutiveFailures = 3;
        org.openqa.selenium.support.ui.Select dropDown;
        List<WebElement> options;
        try {
            dropDown = new org.openqa.selenium.support.ui.Select(findWebElement(locator));
            options = dropDown.getOptions();
        } catch (WebDriverException e) {
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            HealOutcome outcome = CallSiteIntent.heal(HEALING_PORT, buildHealingRequest(locator, stack));
            if (outcome != null && outcome.element() != null) {
                try {
                    dropDown = new org.openqa.selenium.support.ui.Select(outcome.element());
                    options = dropDown.getOptions();
                } catch (WebDriverException healEx) {
                    Ellithium.core.reporting.Reporter.log(
                            "[HEAL] Select setup failed on healed element for " + locator + ": " + healEx.getMessage(),
                            Ellithium.core.logging.LogLevel.WARN);
                    return results;
                }
            } else {
                return results;
            }
        }
        int i = 0;
        while (i < options.size()) {
            try {
                R result = mapper.apply(options.get(i));
                results.add(result);
                i++;
                consecutiveFailures = 0;
            } catch (WebDriverException e) {
                if (!recoverContextOrAlert(e, locator) && SeleniumFailurePolicy.isTerminal(e)) throw e;
                consecutiveFailures++;
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    Ellithium.core.reporting.Reporter.log(
                            "[RECOVER] Skipping select option at index " + i + " after "
                            + maxConsecutiveFailures + " consecutive failures for: " + locator,
                            Ellithium.core.logging.LogLevel.WARN);
                    i++;
                    consecutiveFailures = 0;
                } else {
                    try {
                        dropDown = new org.openqa.selenium.support.ui.Select(findWebElement(locator));
                        options = dropDown.getOptions();
                    } catch (WebDriverException ignored) {
                        break;
                    }
                }
            } catch (IndexOutOfBoundsException e) {
                break;
            }
        }
        return results;
    }

    /**
     * Safely iterates over Select dropdown elements using a consumer function.
     * Re-creates the Select object on each iteration to prevent stale element exceptions.
     * Handles dynamic list size changes gracefully.
     * 
     * @param locator Dropdown element locator
     * @param action Consumer function to apply to each dropdown element
     */
    void forEachSelectElementSafely(By locator, Consumer<org.openqa.selenium.support.ui.Select> action) {
        int currentIndex = 0;
        int consecutiveFailures = 0;
        final int maxConsecutiveFailures = 3;
        
        while (true) {
            List<WebElement> currentElements = null;
            try {
                currentElements = findWebElements(locator);
                if (currentIndex >= currentElements.size()) {
                    break; // No more elements or list shrunk
                }

                WebElement element = currentElements.get(currentIndex);
                org.openqa.selenium.support.ui.Select select = new org.openqa.selenium.support.ui.Select(element);
                action.accept(select);
                currentIndex++;
                consecutiveFailures = 0; // Reset on success
            } catch (WebDriverException e) {
                recoverInListOrRethrow(e,
                        currentElements != null && currentIndex < currentElements.size()
                                ? currentElements.get(currentIndex) : null,
                        locator);
                consecutiveFailures++;
                if (consecutiveFailures >= maxConsecutiveFailures) {
                    Ellithium.core.reporting.Reporter.log(
                            "[RECOVER] Skipping select element at index " + currentIndex + " after "
                            + maxConsecutiveFailures + " interaction failures for: " + locator,
                            Ellithium.core.logging.LogLevel.WARN);
                    currentIndex++;
                    consecutiveFailures = 0;
                }
            } catch (IndexOutOfBoundsException e) {
                break;
            }
        }
    }

    // ──────────────────────── Context Extraction for Tier 2 ────────────────────────

    /**
     * Extracts the user-facing interaction method from the stack (e.g. "sendData", "clickOnElement"),
     * skipping all internal find/heal/retry/recovery/exception-handling plumbing. Delegates to the
     * shared {@link Ellithium.core.ai.dom.ActionStackResolver} so the exclusion is defined exactly
     * once and the model never sees an internal method as the action.
     */
    static String extractActionFromStack(StackTraceElement[] stack) {
        return Ellithium.core.ai.dom.ActionStackResolver.extractAction(stack);
    }

    /**
     * Extracts the caller's POM method name from the stack (e.g., "setUserEmail", "clickLoginBtn").
     */
    private static String extractCallerMethodName(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            if (!isExcludedCallerClass(frame.getClassName())) {
                return frame.getMethodName();
            }
        }
        return "unknown";
    }

    private static boolean isExcludedCallerClass(String cls) {
        return cls.startsWith("Ellithium.") || cls.startsWith("org.openqa.selenium")
                || cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.")
                || cls.startsWith("io.cucumber") || cls.startsWith("io.qameta")
                || cls.startsWith("org.testng") || cls.startsWith("org.junit")
                || cls.startsWith("net.bytebuddy");
    }

    /**
     * Attempts to extract the By field name from source code at the call site.
     */
    private record CachedSource(long mtime, java.util.List<String> lines) {}
    private static final java.util.concurrent.ConcurrentHashMap<String, CachedSource> SOURCE_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String extractFieldNameFromStack(StackTraceElement[] stack, By locator) {
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls.startsWith("Ellithium.") || cls.startsWith("org.openqa.selenium")
                    || cls.startsWith("java.") || cls.startsWith("sun.")) {
                continue;
            }
            return resolveFieldNameFromFrame(frame);
        }
        return null;
    }

    private static String resolveFieldNameFromFrame(StackTraceElement frame) {
        String classFilePart = frame.getClassName().replace('.', '/') + ".java";
        for (String root : new String[]{"src/test/java/", "src/main/java/"}) {
            String path = root + classFilePart;
            if (new java.io.File(path).exists()) {
                try {
                    long mtime = new java.io.File(path).lastModified();
                    CachedSource cached = SOURCE_CACHE.get(path);
                    if (cached == null || cached.mtime() != mtime) {
                        cached = new CachedSource(mtime,
                                java.nio.file.Files.readAllLines(java.nio.file.Paths.get(path)));
                        SOURCE_CACHE.put(path, cached);
                    }
                    java.util.List<String> lines = cached.lines();
                    int lineNum = frame.getLineNumber();
                    if (lineNum >= 1 && lineNum <= lines.size()) {
                        String callLine = lines.get(lineNum - 1).trim();
                        java.util.regex.Matcher m = CALL_LINE_IDENTIFIER.matcher(callLine);
                        while (m.find()) {
                            String candidate = m.group(1);
                            for (int i = Math.min(lineNum - 2, lines.size() - 1); i >= 0; i--) {
                                if (lines.get(i).contains("By " + candidate)
                                        || lines.get(i).contains("By\t" + candidate)) {
                                    return candidate;
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
                break;
            }
        }
        return null;
    }

    /**
     * Extracts the value portion from a By locator's toString().
     * "By.id: emailField" → "emailField", "By.cssSelector: #login" → "#login"
     */
    private static String extractLocatorValue(By locator) {
        String str = locator.toString();
        int colonIdx = str.indexOf(':');
        if (colonIdx >= 0 && colonIdx < str.length() - 1) {
            return str.substring(colonIdx + 1).trim();
        }
        return null;
    }

    // ──────────────────────── Central healing-aware helpers ────────────────────────

    /**
     * Executes a boolean/probe function and returns its result, or {@code defaultValue} on failure.
     * The predicate is POLLED against the present element until it yields a non-{@code false} result
     * or the {@code timeout} budget elapses — so a value that becomes true during the wait (e.g. an
     * element that turns visible after an animation) is caught, exactly like a visibility wait.
     * Honesty is preserved: if the element is present the whole time but the predicate never becomes
     * true (present-but-offscreen/disabled), {@code defaultValue} is returned WITHOUT healing. Only
     * when the locator NEVER resolves at all is healing attempted (Tier 1/2/3), so an intentionally
     * renamed/wrong locator is still resolved and reflected. Heal is the fallback, never a
     * replacement for a locator that already resolves.
     * Methods: isDisplayed/isEnabled/isSelected/isClickable, isTextContains/isAttributeContains/isTextEqual, isElementPresent.
     */
    protected <R> R performAndGetOrDefault(By locator, int timeout, int pollingEvery,
                                            Function<WebElement, R> action, R defaultValue) {
        return performAndGetOrDefault(locator, timeout, pollingEvery, action, defaultValue, false);
    }

    /**
     * As {@link #performAndGetOrDefault(By, int, int, Function, Object)}, but with an explicit
     * {@code heal} switch. When {@code heal} is {@code false} and the locator never resolves,
     * {@code defaultValue} is returned WITHOUT invoking the healing cascade — the contract for a
     * pure existence probe (e.g. {@code isElementPresent}) where a genuinely-absent element must
     * read as absent, not be healed to a near-match.
     */
    protected <R> R performAndGetOrDefault(By locator, int timeout, int pollingEvery,
                                            Function<WebElement, R> action, R defaultValue, boolean heal) {
        // a probe returns a value only: one healed in another frame reads there, then the caller is back in its own frame
        return inActionScope(() -> performAndGetOrDefaultInFrame(locator, timeout, pollingEvery, action, defaultValue, heal));
    }

    private <R> R performAndGetOrDefaultInFrame(By locator, int timeout, int pollingEvery,
                                                Function<WebElement, R> action, R defaultValue, boolean heal) {
        final By resolved = normalizeLocator(locator);
        long deadline = deadlineNanos(timeout);
        final boolean[] everPresent = {false};
        for (int pass = 0; pass < 2; pass++) {
            try {
                return getFluentWaitMillis(remainingMillis(deadline), pollingEvery).until(d -> {
                    WebElement el;
                    try {
                        el = d.findElement(resolved);
                    } catch (NoSuchElementException notPresent) {
                        return null;
                    }
                    everPresent[0] = true;
                    try {
                        R r = action.apply(el);
                        return Boolean.FALSE.equals(r) ? null : r;
                    } catch (StaleElementReferenceException stale) {
                        return null;
                    }
                });
            } catch (WebDriverException e) {
                if (SeleniumFailurePolicy.isTerminal(e)) {
                    if (pass == 0 && recoverContextOrAlert(e, resolved)) continue;
                    return defaultValue;
                }
                if (everPresent[0]) return defaultValue;
                if (!heal) return defaultValue;
                WebElement healed = healOnce(resolved);
                if (healed == null) return defaultValue;
                try {
                    return action.apply(healed);
                } catch (Exception ex) {
                    return defaultValue;
                }
            }
        }
        return defaultValue;
    }

    /**
     * Switches to a frame identified by a {@code By} locator.
     * On {@link org.openqa.selenium.TimeoutException} or
     * {@link org.openqa.selenium.NoSuchFrameException}, healing is triggered via
     * {@link #findWebElement(By)} and the switch is retried on the healed element.
     */
    protected WebDriver performFrameSwitch(By locator, int timeout, int pollingEvery) {
        if (locator == null) {
            throw new IllegalArgumentException("locator must not be null");
        }
        try {
            return getFluentWait(timeout, pollingEvery)
                    .until(org.openqa.selenium.support.ui.ExpectedConditions
                            .frameToBeAvailableAndSwitchToIt(locator));
        } catch (WebDriverException e) {
            try {
                WebElement frame = findWebElement(locator);
                return driver.switchTo().frame(frame);
            } catch (WebDriverException ignored) {
                throw e;
            }
        }
    }

    // ──────────────────────── Stale-element retry helpers ────────────────────────

    protected static final int STALE_MAX_RETRIES = 2;
    private static final long CACHED_HEAL_FALLBACK_TIMEOUT_MS = 5_000L;

    /**
     * Remaining wait budget (ms) until {@code deadlineNanos}. The retry loop shares ONE deadline so
     * the caller's timeout is the TOTAL budget — the first attempt may use the whole of it, so a
     * genuinely slow-to-appear element is waited for up to the full timeout (not a fixed 1/3 slice),
     * while the total still never exceeds the timeout. Floored at 1ms so a wait always does one poll.
     */
    private static long remainingMillis(long deadlineNanos) {
        long rem = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        return rem > 1L ? rem : 1L;
    }

    private static long deadlineNanos(int timeoutSeconds) {
        return System.nanoTime() + (long) timeoutSeconds * 1_000_000_000L;
    }

    /**
     * Corrects a common caller mistake: an XPath expression passed to the WRONG {@code By} strategy
     * — {@code By.id(...)}, {@code By.cssSelector(...)}, {@code By.name(...)}, {@code By.className(...)}
     * — instead of {@link By#xpath}. This produces a locator that can never match (an id/css/name/class
     * lookup on XPath syntax) and that the healing cascade cannot fix either: the XPath punctuation
     * (`[`, `(`, `'`, `@`, `=`) tokenizes into garbage mutation candidates and pollutes the Tier-2
     * semantic query, so both tiers fall through and a plain refactor typo surfaces as an unhealed
     * {@code NoSuchElementException}. Detected by XPath syntax ({@code //}, {@code (//}, {@code ./},
     * {@code ..}, {@code /tag}) regardless of which strategy the value was wrapped in; {@code By.xpath}
     * itself and any locator that doesn't look like XPath are returned unchanged.
     */
    private static final java.util.regex.Pattern BY_TOSTRING =
            java.util.regex.Pattern.compile("By\\.([a-zA-Z]+):\\s*(.*)", java.util.regex.Pattern.DOTALL);

    static By normalizeLocator(By locator) {
        if (locator == null) return null;
        String s = locator.toString();
        java.util.regex.Matcher m = BY_TOSTRING.matcher(s);
        if (!m.matches()) return locator;
        String method = m.group(1);
        String value = m.group(2).trim();
        if ("xpath".equals(method)) {
            return looksLikeCss(value) ? By.cssSelector(value) : locator;
        }
        if (looksLikeXpath(value)) return By.xpath(value);
        return locator;
    }

    private static boolean looksLikeXpath(String v) {
        if (v.isEmpty()) return false;
        return v.startsWith("//") || v.startsWith("(//") || v.startsWith("(/")
                || v.startsWith("./") || v.startsWith("..") || v.startsWith("/*")
                || (v.charAt(0) == '/' && v.length() > 1 && Character.isLetter(v.charAt(1)));
    }

    private static final java.util.regex.Pattern CSS_TAG_SELECTOR =
            java.util.regex.Pattern.compile("^[a-zA-Z][\\w-]*[.#].+");
    private static final java.util.regex.Pattern CSS_BARE_TAG =
            java.util.regex.Pattern.compile("^[a-zA-Z][\\w-]*$");

    /**
     * Detects a CSS-selector-shaped value wrapped in {@code By.xpath(...)} — the reverse of the
     * mistake {@link #looksLikeXpath} catches. Only shapes XPath cannot itself produce: a leading
     * {@code .class}/{@code #id}, a bracket attribute selector (bare {@code [attr='val']} or prefixed
     * with a bare tag, {@code tag[attr='val']}) whose bracket content is not an XPath {@code @attr}
     * predicate, or a bare {@code tag.class}/{@code tag#id} (XPath has no {@code .}/{@code #} directly
     * after a step name). An XPath attribute predicate always names the attribute as {@code @attr}
     * BEFORE any {@code =} — so {@code [@id='x']} is unambiguously XPath, while
     * {@code [data-testid='foo@bar.com']} is unambiguously CSS even though its VALUE contains {@code @}.
     */
    private static boolean looksLikeCss(String v) {
        if (v.isEmpty()) return false;
        char c0 = v.charAt(0);
        if ((c0 == '.' || c0 == '#') && v.length() > 1
                && (Character.isLetter(v.charAt(1)) || v.charAt(1) == '_' || v.charAt(1) == '\\')) {
            return true;
        }
        int bracket = v.indexOf('[');
        int closeBracket = bracket >= 0 ? v.indexOf(']', bracket) : -1;
        if (bracket >= 0 && closeBracket > bracket) {
            String prefix = v.substring(0, bracket);
            boolean validPrefix = prefix.isEmpty() || CSS_BARE_TAG.matcher(prefix).matches();
            if (validPrefix && !isXpathAttributePredicate(v.substring(bracket + 1, closeBracket))) {
                return true;
            }
        }
        return CSS_TAG_SELECTOR.matcher(v).matches();
    }

    /** True when the bracket content names an attribute as {@code @attr} before any {@code =}. */
    private static boolean isXpathAttributePredicate(String bracketContent) {
        int eq = bracketContent.indexOf('=');
        int at = bracketContent.indexOf('@');
        return at >= 0 && (eq < 0 || at < eq);
    }

    /**
     * Visibility-waited find with NO healing, bounded by {@code timeoutMillis}. The user's own
     * locator is always tried FIRST — a previously cached heal is used only as a fallback when the
     * real locator does not resolve in time, so a correct, present locator is never silently
     * replaced by a stale heal. On a visibility timeout it returns the present element if the
     * locator still resolves (so the caller's recovery path can handle a hidden/obscured element);
     * otherwise it surfaces {@link NoSuchElementException} for the heal path. Interactability is the
     * recovery's job, not this find's — gating the find on clickability would heal a
     * present-but-not-yet-clickable element.
     */
    private WebElement rawVisibleElement(By locator, long timeoutMillis, int polling) {
        try {
            return captureOwnHit(locator, getFluentWaitMillis(timeoutMillis, polling)
                    .until(ExpectedConditions.visibilityOfElementLocated(locator)));
        } catch (TimeoutException te) {
            // one immediate shadow probe within the same deadline (the visibility wait above already used timeoutMillis)
            WebElement shadowElement = ShadowDomResolver.findVisibleElement(driver, locator, 0L, polling);
            if (shadowElement != null) return captureOwnHit(locator, shadowElement);
            By cached = HEALING_PORT.getCachedLocator(driver, locator);
            if (cached != null && !cached.equals(locator)) {
                try {
                    WebElement healed = getFluentWaitMillis(Math.min(timeoutMillis, CACHED_HEAL_FALLBACK_TIMEOUT_MS), polling)
                            .until(ExpectedConditions.visibilityOfElementLocated(cached));
                    if (uniqueCachedHit(cached)) {   // as findWebElement: a cached heal that now matches several elements heals afresh
                        ClickEffectMonitor.markHealed(healed, locator, cached);
                        return healed;
                    }
                } catch (WebDriverException ignored) {}
                WebElement shadowHealed = findCachedInShadow(locator, cached);
                if (shadowHealed != null) return shadowHealed;
            }
            List<WebElement> present = driver.findElements(locator);
            if (!present.isEmpty()) return captureOwnHit(locator, present.get(0));
            throw new NoSuchElementException("No element located by " + locator, te);
        }
    }

    /**
     * Presence-waited find with NO healing, bounded by {@code timeoutMillis}. Unlike
     * {@link #rawVisibleElement}, does not require {@code isDisplayed()} — reading a DOM
     * attribute/property does not need the element to be visible, so gating on visibility here
     * only adds a redundant round trip and widens the window for a stale read against an
     * element whose attributes change on their own (an animation, a live status field).
     */
    private WebElement rawPresentElement(By locator, long timeoutMillis, int polling) {
        try {
            return captureOwnHit(locator, getFluentWaitMillis(timeoutMillis, polling)
                    .until(ExpectedConditions.presenceOfElementLocated(locator)));
        } catch (TimeoutException te) {
            WebElement shadowElement = ShadowDomResolver.findElement(driver, locator);
            if (shadowElement != null) return captureOwnHit(locator, shadowElement);
            By cached = HEALING_PORT.getCachedLocator(driver, locator);
            if (cached != null && !cached.equals(locator)) {
                try {
                    WebElement healed = getFluentWaitMillis(Math.min(timeoutMillis, CACHED_HEAL_FALLBACK_TIMEOUT_MS), polling)
                            .until(ExpectedConditions.presenceOfElementLocated(cached));
                    if (uniqueCachedHit(cached)) return healed;
                } catch (WebDriverException ignored) {}
                WebElement shadowHealed = findCachedInShadow(locator, cached);
                if (shadowHealed != null) return shadowHealed;
            }
            throw new NoSuchElementException("No element located by " + locator, te);
        }
    }

    private boolean uniqueCachedHit(By cached) {
        try {
            return driver.findElements(cached).size() == 1;
        } catch (WebDriverException e) {
            return false;
        }
    }

    /**
     * Records the baseline of an element the user's OWN locator just resolved, before the action runs on it (as
     * {@link #findWebElement(By)} does), so a later heal of this locator starts warm (Tier 1 and the Tier-2 gate use the
     * baseline). Never called for an element reached through a cached heal. A capture can never fail or block the
     * action: it is one script round trip after the wait has returned (never inside its polling), skipped for a node already captured moments ago, and any error is ignored.
     */
    WebElement captureOwnHit(By locator, WebElement element) {
        try {
            BaselineStore.capture(driver, locator, element);
        } catch (RuntimeException ignored) {
            // a baseline is an optimisation for a later heal; the action must go on regardless
        }
        return element;
    }

    /**
     * State query ({@code isElementSelected} / {@code isElementEnabled}): reads the state like {@link #performAndGetOrDefault} without healing,
     * and when the locator matches nothing, reuses a heal already validated for it in this run (one unambiguous hit only). It never starts
     * a new heal: a state query is often a polling predicate called before the page renders, and healing on every tick would multiply the
     * chance of landing on a look-alike. {@code control} maps the element to the one that carries the state (null: no such control).
     */
    <R> R stateQueryOrDefault(By locator, int timeout, int pollingEvery, Function<WebElement, R> action, R defaultValue,
                              java.util.function.UnaryOperator<WebElement> control) {
        R r = performAndGetOrDefault(locator, timeout, pollingEvery, action, defaultValue, false);
        if (!java.util.Objects.equals(r, defaultValue)) return r;
        final By resolved = normalizeLocator(locator);
        // no validated heal for this locator: nothing to reuse, and no further DOM call (the common case costs nothing extra)
        By cached;
        try {
            cached = HEALING_PORT.getCachedLocator(driver, resolved);
        } catch (WebDriverException e) {
            return r;
        }
        if (cached == null || cached.equals(resolved)) return r;
        // presence checks run with the test's implicit wait suspended: a missing element must not block for the implicit timeout
        java.time.Duration implicitWait = null;
        try {
            try {
                implicitWait = driver.manage().timeouts().getImplicitWaitTimeout();
                if (!implicitWait.isZero()) driver.manage().timeouts().implicitlyWait(java.time.Duration.ZERO);
            } catch (WebDriverException | UnsupportedOperationException ignored) {
                implicitWait = null;
            }
            if (!driver.findElements(resolved).isEmpty()) return r;     // present, and its state is the answer
            List<WebElement> hits = driver.findElements(cached);
            if (hits.size() != 1) return r;
            WebElement el = control.apply(hits.get(0));
            return el == null ? r : action.apply(el);
        } catch (WebDriverException e) {
            return r;
        } finally {
            if (implicitWait != null && !implicitWait.isZero()) {
                try { driver.manage().timeouts().implicitlyWait(implicitWait); } catch (WebDriverException ignored) { }
            }
        }
    }

    /**
     * The single locator-healing call used by the retry helpers, fired at most once per operation.
     * Returns the healed element, or {@code null} when healing did not resolve one.
     */
    private WebElement healOnce(By locator) {
        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        HealOutcome outcome = CallSiteIntent.heal(HEALING_PORT, buildHealingRequest(locator, stack));
        if (outcome == null || outcome.element() == null) return null;
        ClickEffectMonitor.markHealed(outcome.element(), locator, outcome.reconstructedLocator());
        return outcome.element();
    }

    /**
     * Per-element recovery for the multi-element loops: rethrows terminal failures
     * (session/alert/context) immediately, scrolls the current element into view for a
     * recoverable interaction failure, and is a no-op otherwise (the loop re-finds or skips).
     * Never heals — a non-empty list means the locator already resolved.
     */
    private void recoverInListOrRethrow(WebDriverException e, WebElement current, By locator) {
        if (recoverContextOrAlert(e, locator)) return;
        if (SeleniumFailurePolicy.isTerminal(e)) throw e;
        if (SeleniumFailurePolicy.classify(e) == SeleniumFailurePolicy.FailureClass.RECOVER_INTERACTION) {
            recovery.scrollToCenter(current);
        }
    }

    /**
     * Active recovery for the non-healable context failures: clears a blocking alert ({@code ALERT})
     * or restores a lost frame/window context ({@code CONTEXT}) so the original action can be retried.
     * Returns true only when such a failure was handled — the caller should then retry; otherwise the
     * caller proceeds with its normal heal/rethrow logic.
     */
    private boolean recoverContextOrAlert(WebDriverException e, By locator) {
        SeleniumFailurePolicy.FailureClass fc = SeleniumFailurePolicy.classify(e);
        if (fc == SeleniumFailurePolicy.FailureClass.ALERT) return recovery.handleUnexpectedAlert();
        if (fc == SeleniumFailurePolicy.FailureClass.CONTEXT) return recovery.recoverContext(locator, e);
        return false;
    }

    /**
     * Runs a value-returning or void interaction in the action scope: when a heal during it is found in another document of the page
     * (a frame), the interaction runs there and the driver returns to the caller's frame afterwards, also on failure. Element-returning
     * APIs (findWebElement, element-returning waits) do not use it: the driver stays where the returned element lives.
     */
    <R> R inActionScope(java.util.function.Supplier<R> body) {
        CallSiteIntent.enterAction();
        try {
            return body.get();
        } finally {
            CallSiteIntent.exitAction(driver);
        }
    }

    void inActionScopeRun(Runnable body) {
        CallSiteIntent.enterAction();
        try {
            body.run();
        } finally {
            CallSiteIntent.exitAction(driver);
        }
    }

    /** Identifiers on a call-site source line (field-name resolution); compiled once. */
    private static final java.util.regex.Pattern CALL_LINE_IDENTIFIER = java.util.regex.Pattern.compile("(?:this\\.)?([a-zA-Z_][a-zA-Z0-9_]*)");

    void performWithStaleRetry(By locator, int timeout, int polling,
                                         Consumer<WebElement> action) {
        // an action healed inside a child frame runs there; afterwards the caller is back in its own frame
        CallSiteIntent.enterAction();
        try {
            performWithStaleRetryInFrame(locator, timeout, polling, action);
        } finally {
            CallSiteIntent.exitAction(driver);
        }
    }

    private void performWithStaleRetryInFrame(By locator, int timeout, int polling, Consumer<WebElement> action) {
        locator = normalizeLocator(locator);
        long deadline = deadlineNanos(timeout);
        WebDriverException lastException = null;
        boolean healed = false;
        WebElement lastResolved = null;
        for (int attempt = 0; attempt <= STALE_MAX_RETRIES; attempt++) {
            WebElement el;
            try {
                el = rawVisibleElement(locator, remainingMillis(deadline), polling);
            } catch (StaleElementReferenceException e) {
                lastException = e;
                continue;
            } catch (WebDriverException e) {
                lastException = e;
                if (recoverContextOrAlert(e, locator)) continue;
                if (!SeleniumFailurePolicy.shouldHeal(e)) throw e;
                if (healed) continue;
                healed = true;
                el = healOnce(locator);
                if (el == null) continue;
            }
            lastResolved = el;
            try {
                if (!el.isEnabled()) {
                    recovery.awaitClickable(el, remainingMillis(deadline), polling);
                }
                action.accept(el);
                return;
            } catch (StaleElementReferenceException | NoSuchElementException e) {
                lastException = e;
            } catch (UnexpectedTagNameException e) {
                if (healed) throw e;
                healed = true;
                WebElement healedEl = healOnce(locator);
                if (healedEl == null) throw e;
                lastResolved = healedEl;
                try {
                    action.accept(healedEl);
                    return;
                } catch (WebDriverException retryEx) {
                    throw e;
                }
            } catch (WebDriverException e) {
                lastException = e;
                SeleniumFailurePolicy.FailureClass fc = SeleniumFailurePolicy.classify(e);
                if (fc == SeleniumFailurePolicy.FailureClass.RECOVER_INTERACTION) {
                    // Recover on the element we actually resolved (which may be a healed element
                    // whose original locator no longer resolves), not just by re-querying the locator.
                    WebElement target = recovery.resolveInteractable(locator, remainingMillis(deadline), polling);
                    if (target == null) target = el;
                    recovery.scrollToCenter(target);
                    recovery.awaitClickable(target, remainingMillis(deadline), polling);
                    try { action.accept(target); return; }
                    catch (WebDriverException retryEx) { lastException = retryEx; lastResolved = target; }
                    if (!healed) {
                        healed = true;
                        WebElement healedEl = healOnce(locator);
                        if (healedEl != null) {
                            lastResolved = healedEl;
                            try { action.accept(healedEl); return; }
                            catch (WebDriverException he) { lastException = he; }
                        }
                    }
                } else if (fc == SeleniumFailurePolicy.FailureClass.ALERT
                        || fc == SeleniumFailurePolicy.FailureClass.CONTEXT) {
                    if (!recoverContextOrAlert(e, locator)) throw e;
                } else if (fc != SeleniumFailurePolicy.FailureClass.RELOCATE) {
                    throw e;
                }
            }
        }
        if (InteractiveElements.isPlainClick(extractActionFromStack(Thread.currentThread().getStackTrace()))) {
            WebElement target = recovery.resolveInteractable(locator, remainingMillis(deadline), polling);
            if (target == null) target = lastResolved;
            if (target == null && !healed) target = healOnce(locator);
            if (recovery.jsClick(target)) {
                Ellithium.core.reporting.Reporter.log(
                        "[RECOVER] JS-clicked after native click was blocked for " + locator,
                        Ellithium.core.logging.LogLevel.INFO_YELLOW);
                return;
            }
        }
        if (lastException != null) throw lastException;
    }

    <R> R performAndGet(By locator, int timeout, int polling,
                                   Function<WebElement, R> action) {
        return performAndGet(locator, timeout, polling, action, true);
    }

    /**
     * As {@link #performAndGet(By, int, int, Function)}, but with an explicit
     * {@code requireVisibility} switch. Pure attribute/property reads pass {@code false} — they
     * only need the element present, and skipping the visibility check removes a redundant round
     * trip on the hot path of every such read.
     */
    <R> R performAndGet(By locator, int timeout, int polling,
                                   Function<WebElement, R> action, boolean requireVisibility) {
        // a read healed inside a child frame runs there; afterwards the caller is back in its own frame
        CallSiteIntent.enterAction();
        try {
            return performAndGetInFrame(locator, timeout, polling, action, requireVisibility);
        } finally {
            CallSiteIntent.exitAction(driver);
        }
    }

    private <R> R performAndGetInFrame(By locator, int timeout, int polling, Function<WebElement, R> action, boolean requireVisibility) {
        locator = normalizeLocator(locator);
        long deadline = deadlineNanos(timeout);
        WebDriverException lastException = null;
        boolean healed = false;
        for (int attempt = 0; attempt <= STALE_MAX_RETRIES; attempt++) {
            WebElement el;
            try {
                el = requireVisibility
                        ? rawVisibleElement(locator, remainingMillis(deadline), polling)
                        : rawPresentElement(locator, remainingMillis(deadline), polling);
            } catch (StaleElementReferenceException e) {
                lastException = e;
                continue;
            } catch (WebDriverException e) {
                lastException = e;
                if (recoverContextOrAlert(e, locator)) continue;
                if (!SeleniumFailurePolicy.shouldHeal(e)) throw e;
                if (healed) continue;
                healed = true;
                el = healOnce(locator);
                if (el == null) continue;
            }
            try {
                return action.apply(el);
            } catch (StaleElementReferenceException | NoSuchElementException e) {
                lastException = e;
            } catch (UnexpectedTagNameException e) {
                if (healed) throw e;
                healed = true;
                WebElement healedEl = healOnce(locator);
                if (healedEl == null) throw e;
                try {
                    return action.apply(healedEl);
                } catch (WebDriverException retryEx) {
                    throw e;
                }
            } catch (WebDriverException e) {
                lastException = e;
                SeleniumFailurePolicy.FailureClass fc = SeleniumFailurePolicy.classify(e);
                if (fc == SeleniumFailurePolicy.FailureClass.RECOVER_INTERACTION) {
                    WebElement target = recovery.resolveInteractable(locator, remainingMillis(deadline), polling);
                    if (target != null) {
                        try { return action.apply(target); }
                        catch (WebDriverException retryEx) { lastException = retryEx; }
                    }
                    if (!healed) {
                        healed = true;
                        WebElement healedEl = healOnce(locator);
                        if (healedEl != null) {
                            try { return action.apply(healedEl); }
                            catch (WebDriverException he) { lastException = he; }
                        }
                    }
                } else if (fc == SeleniumFailurePolicy.FailureClass.ALERT
                        || fc == SeleniumFailurePolicy.FailureClass.CONTEXT) {
                    if (!recoverContextOrAlert(e, locator)) throw e;
                } else if (fc != SeleniumFailurePolicy.FailureClass.RELOCATE) {
                    throw e;
                }
            }
        }
        if (lastException != null) throw lastException;
        throw new IllegalStateException("performAndGet: loop exited without result or exception");
    }
}

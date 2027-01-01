package Ellithium.core.ai.healing;

import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.scoring.LocatorMutationEngine;
import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.AttrBag;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.io.*;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tier 1 — Algorithmic locator healing via stored element fingerprints.
 *
 * <h2>Multi-fingerprint history</h2>
 * Each locator key retains the last {@value #MAX_HISTORY} fingerprints (ring buffer).
 * On heal, the candidate is scored against ALL stored fingerprints; the maximum is used.
 * This handles elements that have oscillated through multiple states across test runs.
 *
 * <h2>Healing cascade within Tier 1</h2>
 * <ol>
 *   <li><b>Mutation pre-pass</b> — O(1) broken-locator mutations via
 *       {@link LocatorMutationEngine} (covers convention renames, attribute swaps)</li>
 *   <li><b>Attribute pre-search</b> — direct lookups on the most stable stored
 *       attributes before any broad DOM scan</li>
 *   <li><b>Tag-narrowed, visibility-filtered DOM scan</b> — scans only elements of
 *       the same tag type, skipping hidden/disabled elements</li>
 * </ol>
 */
public class BaselineStore {
    // compiled once (were String.matches / replaceAll / split calls that compile the regex on every call)
    private static final java.util.regex.Pattern CAMEL_BOUNDARY = java.util.regex.Pattern.compile("([a-z])([A-Z])");
    private static final java.util.regex.Pattern NON_ALNUM_RUN = java.util.regex.Pattern.compile("[^a-z0-9]+");


    /** System property to disable disk/SQLite reads and writes for isolated or ephemeral runs (CI, tests). */
    public static final String DISABLE_DISK_PROPERTY = "ellithium.ai.disableBaselineDisk";

    private static boolean isDiskDisabled() {
        return Boolean.getBoolean(DISABLE_DISK_PROPERTY);
    }

    private static final String BASELINE_FILE = Ellithium.config.management.ConfigContext.DEFAULT_OUTPUT_FOLDER
            + File.separator + "healing-baselines.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Object LOCK = new Object();
    static final int MAX_HISTORY = 3;

    private static final double PRE_SEARCH_EXACT_THRESHOLD  = 0.85;
    private static final double PRE_SEARCH_FUZZY_THRESHOLD  = 0.80;
    private static final double PRE_SEARCH_NAME_THRESHOLD   = 0.75;

    /**
     * In-memory store: locatorKey → immutable ordered list of up to MAX_HISTORY fingerprints.
     * Newest fingerprint is always LAST in the list.
     * The list itself is replaced atomically via ConcurrentHashMap.compute().
     */
    private static final ConcurrentHashMap<String, List<ElementFingerprint>> baselines =
            new ConcurrentHashMap<>();
    private static final BaselineSqliteStorage SQLITE = BaselineSqliteStorage.getDefault();
    private static final java.util.Set<String> dirtyKeys = ConcurrentHashMap.newKeySet();
    private static volatile boolean loaded = false;

    // ──────────────────────── Capture ────────────────────────

    /**
     * Captures the genuine element found directly by its locator (ground truth, always trusted).
     */
    public static void capture(WebDriver driver, By locator, WebElement element) {
        capture(driver, locator, element, 1.0, 0);
    }

    /**
     * Captures and stores a fingerprint for an element, gated by heal confidence.
     *
     * <p>A heal whose confidence is below {@code ai.healing.storeThreshold} is used for the
     * current action but NOT persisted — this prevents a low-confidence guess (e.g. a Tier 3
     * cosine of 0.74 picking the wrong heading) from poisoning the baseline store.</p>
     *
     * <p>A heal (tier &gt; 0) only extends an existing history; it never creates the first baseline of a locator.</p>
     *
     * @param confidence heal confidence 0.0–1.0 (1.0 = element found directly, not healed)
     * @param tier       originating tier (0 = direct find, 1/3/4 = heal tiers) — for logging
     */
    public static void capture(WebDriver driver, By locator, WebElement element,
                               double confidence, int tier) {
        if (AIConfigLoader.getHealingStrategy() == null
                || AIConfigLoader.getHealingStrategy() == HealingStrategy.DISABLED) {
            return;
        }
        try {
            ensureLoaded();
            if (tier > 0 && confidence < AIConfigLoader.getHealingStoreThreshold()) {
                Reporter.log(String.format(
                        "BaselineStore: Tier %d heal used (confidence=%.2f) but NOT persisted "
                        + "(below store threshold %.2f) — baseline left untouched",
                        tier, confidence, AIConfigLoader.getHealingStoreThreshold()), LogLevel.DEBUG);
                return;
            }
            if (tier == 0 && capturedMomentsAgo(driver, locator, element)) return;
            ElementFingerprint fp = ElementFingerprint.capture(driver, locator, element);
            if (tier > 0 && fp.computeDynamicMax() < 15) {
                Reporter.log(String.format(
                        "BaselineStore: Tier %d heal has tag-only signal (dynamicMax<15) — skipping persist",
                        tier), LogLevel.DEBUG);
                return;
            }
            // the fingerprint already read the page URL: derive the key from it instead of a second round trip
            String key = (fp.getPageUrl() != null && !(driver instanceof io.appium.java_client.AppiumDriver))
                    ? AISelfHealer.pageContextOfUrl(fp.getPageUrl()) + "##" + locator
                    : pageKey(driver, locator.toString());
            if (tier > 0) {
                List<ElementFingerprint> known = baselines.get(key);
                if (known == null || known.isEmpty()) {
                    // a heal never creates the FIRST baseline of a locator: without one it was decided from the locator text alone (cold
                    // start), and storing its element would make every later lookup of the same locator a "warm" heal that confirms
                    // that guess. Only the user's own working locator (tier 0) starts a history; heals extend an existing one.
                    Reporter.log("BaselineStore: cold-start heal used for this action but not stored as the locator's baseline", LogLevel.DEBUG);
                    return;
                }
            }
            baselines.compute(key, (k, existing) -> {
                List<ElementFingerprint> updated = new ArrayList<>();
                if (existing != null && !existing.isEmpty()) {
                    if (sameSnapshot(existing.get(existing.size() - 1), fp)) {
                        // an unchanged element refreshes its latest snapshot (lastSeen) instead of evicting an older,
                        // different one: the history keeps up to MAX_HISTORY distinct states of the element
                        updated.addAll(existing.subList(0, existing.size() - 1));
                        updated.add(fp);
                        return List.copyOf(updated);
                    }
                    int start = Math.max(0, existing.size() - (MAX_HISTORY - 1));
                    updated.addAll(existing.subList(start, existing.size()));
                }
                updated.add(fp);
                return List.copyOf(updated);
            });
            dirtyKeys.add(key);
            saveToDiskAsync();
        } catch (Exception e) {
            Reporter.log("BaselineStore: capture failed (non-fatal): " + e.getMessage(), LogLevel.WARN);
        }
    }

    // A direct find of the same DOM node (same W3C element id) for the same locator within this window is not captured
    // again: the node cannot have moved to another page, and its snapshot was taken moments ago. A new node, or the same
    // locator after the window, captures as before. Per driver session, bounded.
    private static final long RECAPTURE_WINDOW_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
    private static final int RECENT_CAPTURES_MAX = 4_096;
    private record RecentCapture(String elementId, long atNanos) {}
    private static final Map<WebDriver, Map<String, RecentCapture>> RECENT_CAPTURES =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** True when this locator resolved to this very node within the recapture window (and records the capture otherwise). */
    private static boolean capturedMomentsAgo(WebDriver driver, By locator, WebElement element) {
        WebElement raw = element;
        for (int i = 0; i < 4 && raw instanceof org.openqa.selenium.WrapsElement w; i++) raw = w.getWrappedElement();   // listener proxies
        String id = raw instanceof org.openqa.selenium.remote.RemoteWebElement r ? r.getId() : null;
        if (id == null || driver == null) return false;
        Map<String, RecentCapture> recent = RECENT_CAPTURES.computeIfAbsent(driver, d -> new java.util.concurrent.ConcurrentHashMap<>());
        long now = System.nanoTime();
        String key = locator.toString();
        RecentCapture last = recent.get(key);
        if (last != null && last.elementId().equals(id) && now - last.atNanos() < RECAPTURE_WINDOW_NANOS) return true;
        if (recent.size() >= RECENT_CAPTURES_MAX) recent.clear();
        recent.put(key, new RecentCapture(id, now));
        return false;
    }

    // ──────────────────────── Lookup ────────────────────────

    static String pageKey(WebDriver driver, String locatorString) {
        return AISelfHealer.pageContext(driver) + "##" + locatorString;
    }

    /**
     * True when the candidate is a same-text twin of the baseline in an OPPOSING page region, by the engine's landmark grouping
     * ({@link ElementFingerprint#isOpposingSemanticLandmark}: top chrome = banner / navigation / search, footer = contentinfo, dialog):
     * the classic removed-header-link / identical-footer-link over-heal. A navigation inside or outside a header (banner vs navigation)
     * is the same top chrome and never counts; main, form and id anchors never count. Tier 1 then never auto-commits; Tier 2 decides.
     */
    static boolean crossRegionTwin(String baseLandmark, String baseText, String candLandmark, String candText) {
        if (!ElementFingerprint.isOpposingSemanticLandmark(baseLandmark, candLandmark)) return false;
        return baseText != null && !baseText.isBlank() && ElementFingerprint.textsEqualNormalizedIgnoreCase(baseText, candText);
    }

    private static final String LIVE_REGION_JS = Ellithium.core.ai.dom.CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS
            + "var e=arguments[0]; return [getLandmark(e), clean(e.innerText||e.textContent||'',240)];";

    /** {@link #crossRegionTwin} for a live element (one script round trip, only when the baseline sits in a known page region). */
    private static boolean liveCrossRegionTwin(WebDriver driver, ElementFingerprint baseline, WebElement el) {
        String baseLm = baseline.effectiveLandmark();
        // only a baseline inside a grouped page region (top chrome, footer, dialog) can have an opposing twin: no round trip otherwise
        boolean grouped = ElementFingerprint.isOpposingSemanticLandmark(baseLm, "contentinfo") || ElementFingerprint.isOpposingSemanticLandmark(baseLm, "banner");
        if (!grouped || baseline.getText() == null || baseline.getText().isBlank()
                || !(driver instanceof org.openqa.selenium.JavascriptExecutor js)) return false;
        try {
            Object r = js.executeScript(LIVE_REGION_JS, el);
            if (r instanceof List<?> l && l.size() == 2) {
                return crossRegionTwin(baseLm, baseline.getText(), l.get(0) == null ? null : l.get(0).toString(),
                        l.get(1) == null ? null : l.get(1).toString());
            }
        } catch (Exception ignored) {
            // unknown region: keep the existing Tier-1 behaviour
        }
        return false;
    }

    private static final Gson SNAPSHOT_GSON = new Gson();

    /** True when two fingerprints carry identical persisted content apart from their capture time. */
    static boolean sameSnapshot(ElementFingerprint a, ElementFingerprint b) {
        if (a == null || b == null) return false;
        // cheap fields first: any difference here is also a difference of the serialized trees below
        if (!java.util.Objects.equals(a.getTagName(), b.getTagName()) || !java.util.Objects.equals(a.getId(), b.getId())
                || !java.util.Objects.equals(a.getText(), b.getText()) || !java.util.Objects.equals(a.getName(), b.getName())
                || !java.util.Objects.equals(a.getClassName(), b.getClassName()) || !java.util.Objects.equals(a.getHref(), b.getHref())
                || !java.util.Objects.equals(a.getAriaLabel(), b.getAriaLabel()) || !java.util.Objects.equals(a.getValue(), b.getValue())
                || !java.util.Objects.equals(a.getLandmark(), b.getLandmark()) || !java.util.Objects.equals(a.getNeighborText(), b.getNeighborText())
                || !java.util.Objects.equals(a.getIdXPath(), b.getIdXPath()) || !java.util.Objects.equals(a.getPageUrl(), b.getPageUrl())) {
            return false;
        }
        try {
            com.google.gson.JsonObject ja = SNAPSHOT_GSON.toJsonTree(a).getAsJsonObject();
            com.google.gson.JsonObject jb = SNAPSHOT_GSON.toJsonTree(b).getAsJsonObject();
            ja.remove("lastSeenEpoch");
            jb.remove("lastSeenEpoch");
            // the structural signature carries layout ratios that move with viewport and content: not a new state of the element
            ja.remove("struct");
            jb.remove("struct");
            return ja.equals(jb);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Returns the most recent fingerprint for a locator key, or null if absent.
     */
    public static ElementFingerprint getBaseline(String locatorKey) {
        ensureLoaded();
        List<ElementFingerprint> history = baselines.get(locatorKey);
        if (history == null || history.isEmpty()) return null;
        // rotating content fields learned from the history are dropped (same object when history agrees)
        return BaselineStability.of(history).latest();
    }

    /**
     * Returns the most recent fingerprint for a locator on the driver's current page,
     * or null if absent. Page-namespaced so the same locator string on two different
     * pages/routes does not collide.
     */
    public static ElementFingerprint getBaseline(WebDriver driver, By locator) {
        return getBaseline(pageKey(driver, locator.toString()));
    }

    /**
     * Returns the full fingerprint history (up to MAX_HISTORY entries) for a locator key.
     * Newest last. Returns an empty list if no baseline exists.
     */
    static List<ElementFingerprint> getAllBaselines(String locatorKey) {
        ensureLoaded();
        List<ElementFingerprint> history = baselines.get(locatorKey);
        return history != null ? history : List.of();
    }

    /**
     * Removes a stored baseline entry by its locator key and schedules a disk flush.
     * Use this to prune a stale or deliberately changed locator so it stops being healed
     * to the old element. Returns true if an entry was found and removed.
     */
    static boolean removeKey(String locatorKey) {
        ensureLoaded();
        boolean removed = baselines.remove(locatorKey) != null;
        if (removed) {
            dirtyKeys.remove(locatorKey);
            if (!isDiskDisabled()) {
                SQLITE.delete(locatorKey);
                saveToDiskAsync();
            }
        }
        return removed;
    }

    // ──────────────────────── Tier 1 Algorithmic Healing ────────────────────────

    /**
     * Attempts to heal a broken locator using stored baseline fingerprints.
     *
     * <p>Three-step cascade:
     * <ol>
     *   <li>Mutation pre-pass via {@link LocatorMutationEngine}</li>
     *   <li>Attribute-targeted direct lookups (data-testid, aria-label, placeholder, name)</li>
     *   <li>Tag-narrowed, visibility-filtered full DOM scan</li>
     * </ol>
     */
    public static HealOutcome tryAlgorithmicHeal(WebDriver driver, By brokenLocator,
                                                  StackTraceElement[] stackTrace, String actionType) {
        return tryAlgorithmicHeal(driver, brokenLocator, stackTrace, actionType, null);
    }

    /**
     * As {@link #tryAlgorithmicHeal(WebDriver, By, StackTraceElement[], String)}, additionally
     * collecting Tier 1's abstained near-miss candidates into {@code hints} for a later tier.
     * {@code hints} may be null.
     */
    public static HealOutcome tryAlgorithmicHeal(WebDriver driver, By brokenLocator,
                                                  StackTraceElement[] stackTrace, String actionType,
                                                  HealingHints hints) {
        ensureLoaded();
        // stabilized view: latest entry minus rotating content fields; identical objects when history agrees
        BaselineStability.View stableView = BaselineStability.of(baselines.get(pageKey(driver, brokenLocator.toString())));
        List<ElementFingerprint> history = stableView.history();
        ElementFingerprint baseline = stableView.latest();

        String category = Ellithium.core.ai.HealingTelemetryStore.categoryForAction(actionType);
        HealingContextBuilder.SourceLocation srcLoc = HealingContextBuilder.resolveSourceLocation(stackTrace);
        String callerMethod = (srcLoc != null) ? srcLoc.methodName : null;
        String fieldName = (srcLoc != null) ? srcLoc.fieldName : null;

        boolean switchedFrame = (baseline != null) && baseline.enterIframeContext(driver);
        if (switchedFrame) {
            Reporter.log("BaselineStore: element is inside iframe — switched frame context for Tier 1 heal",
                    LogLevel.DEBUG);
        }
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            boolean broadRetry = (hints != null && hints.isForceBroadPool());
            boolean semanticOnly = AIConfigLoader.isSemanticOnlyScoring();
            if (!broadRetry && !semanticOnly) {
                // Mutation pass runs even without a baseline (cold start): it has its own
                // token-based abstain/hand-off logic for that case.
                // a cold-start hit taken without a baseline must be displayed, except for presence waits and attribute reads (hidden
                // inputs legitimately carry values); the flag is read on the cold path only
                boolean interactive = ColdIntent.parse(null, actionType, null).needsVisibleTarget();
                LocatorMutationEngine.MutationHit mutationHit =
                        LocatorMutationEngine.findMutationHit(brokenLocator, driver, baseline, hints, interactive);
                WebElement mutationMatch = mutationHit == null ? null : mutationHit.element();
                if (mutationMatch != null && baseline != null && liveCrossRegionTwin(driver, baseline, mutationMatch)) {
                    Reporter.log("BaselineStore: mutation hit is a same-text twin in another page region — deferred to Tier 2", LogLevel.DEBUG);
                    mutationMatch = null;
                }
                if (mutationMatch != null && baseline == null && !ColdIntent.of(brokenLocator, actionType).compatibleLive(driver, mutationMatch)) {
                    // the action cannot act on this element (typing into a read-only field, a dropdown action on a non-select, ...):
                    // never stored or returned; the other candidates are ranked by Tier 2
                    Reporter.log("BaselineStore: cold-start mutation hit is incompatible with " + actionType + " — deferred to Tier 2", LogLevel.DEBUG);
                    if (hints != null) hints.add(mutationMatch, null, 0.0, "cold-start mutation hit incompatible with the action", 1);
                    mutationMatch = null;
                }
                if (mutationMatch != null) {
                    if (baseline != null && hints != null && Ellithium.core.ai.fusion.FusionRuntime.active()) {
                        // learned-ranker modes: NO fixed 0.92 accept. The mutation hit becomes one more candidate of the unified scorer and is
                        // accepted only if the calibrated ranker says so. (Linear mode keeps the shortcut below unchanged.)
                        hints.add(mutationMatch, null, 0.0, "mutation-candidate", 1);
                    } else {
                        // the hit's real confidence (its cross-validated baseline similarity; fixed only at cold start): a weak
                        // hit still serves this action, but below ai.healing.storeThreshold it is neither stored nor patched
                        double score = mutationHit.score();
                        acceptHeal(driver, brokenLocator, mutationMatch, score, null, category);
                        return HealOutcome.of(mutationMatch, score, 1);
                    }
                }

                if (baseline != null) {
                    Reporter.log("BaselineStore: Baseline found (" + history.size() + " history entries) for "
                            + brokenLocator + " — Tier 1 healing", LogLevel.DEBUG);

                    WebElement attrMatch = tryAttributePreSearch(driver, baseline, history);
                    if (attrMatch != null && liveCrossRegionTwin(driver, baseline, attrMatch)) {
                        Reporter.log("BaselineStore: attribute pre-search hit is a same-text twin in another page region — deferred to Tier 2", LogLevel.DEBUG);
                        attrMatch = null;
                    }
                    if (attrMatch != null) {
                        double score = scoreBestHistory(attrMatch, history);
                        Reporter.log("BaselineStore: Tier 1 MATCH via attribute pre-search — score="
                                + String.format("%.2f", score), LogLevel.INFO_GREEN);
                        acceptHeal(driver, brokenLocator, attrMatch, score, null, category);
                        return HealOutcome.of(attrMatch, score, 1);
                    }
                }
            }

            // V8 Single-Shot Candidate Harvesting & Dual-Condition Margin Gate
            SemanticLocatorResolver.ElementCategory semCat = SemanticLocatorResolver.categorizeAction(actionType);
            String canonicalCat = broadRetry ? "ANY" : ((semCat != null) ? semCat.name() : "ANY");
            if (!broadRetry && "CHECK".equals(canonicalCat)) {
                String actLower = (actionType != null) ? actionType.toLowerCase(Locale.ROOT) : "";
                if (!actLower.contains("check") && !actLower.contains("radio") && !actLower.contains("switch")
                        && !actLower.equals("iselementselected")) {
                    canonicalCat = "ANY";
                }
            } else if (!broadRetry && "TYPE".equals(canonicalCat) && baseline != null
                    && !ElementFingerprint.isEditableControl(baseline.getTagName(), baseline.getType(), baseline.getRole())) {
                canonicalCat = "CLICK";
            }
            int cap = 1200;
            // an empty (or failed) narrow harvest falls back to ANY inside harvestCandidates
            List<Map<String, Object>> harvested = Ellithium.core.ai.dom.CandidateAttributeBatcher.harvestCandidates(driver, canonicalCat, cap);
            // a container baseline (not a native control): its most similar same-tag elements join the pool even when the harvester skipped them
            if (baseline != null && ContainerSupplement.applies(baseline)) {
                harvested = ContainerSupplement.extend(driver, baseline, harvested);
            }
            if (harvested != null && !harvested.isEmpty()) {
                Tier1ScanOutcome outcome = evaluateHarvestedCandidates(driver, baseline, history, harvested, brokenLocator, actionType, callerMethod, fieldName, hints);
                if (outcome != null && outcome.status() == Tier1ScanOutcome.Status.DECISIVE) {
                    Reporter.log("BaselineStore: Tier 1 MATCH via V8 harvester — score=" + String.format("%.2f", outcome.score())
                            + " | " + outcome.reasoning() + " | locator=" + outcome.reconstructedLocator(), LogLevel.INFO_GREEN);
                    acceptHeal(driver, brokenLocator, outcome.element(), outcome.score(), outcome.reconstructedLocator(), category);
                    return HealOutcome.of(outcome.element(), outcome.reconstructedLocator(), outcome.score(), 1);
                }
                Reporter.log("BaselineStore: Tier 1 V8 scan yielded outcome " + (outcome != null ? outcome.status() : "NULL")
                        + " — yielding to Tier 2", LogLevel.DEBUG);
                return null;
            }

            // Fallback path (Appium native or headless JS disabled where harvestCandidates returned null)
            if (baseline == null) {
                Reporter.log("BaselineStore: No baseline for " + brokenLocator
                        + " — skipping remaining Tier 1 steps", LogLevel.DEBUG);
                HealingTelemetryStore.record(1, brokenLocator.toString(), null, 0.0, false, null, category);
                return null;
            }

            ScoredCandidate best = findBestMatch(driver, baseline, history);

            if (best == null) {
                Reporter.log("BaselineStore: Tier 1 found no candidates in DOM", LogLevel.DEBUG);
                HealingTelemetryStore.record(1, brokenLocator.toString(), null, 0.0, false, null, category);
                return null;
            }

            double acceptBar = AIConfigLoader.getHealingStoreThreshold();
            if (best.score >= acceptBar) {
                Reporter.log("BaselineStore: Tier 1 MATCH — score=" + String.format("%.2f", best.score)
                        + " | " + best.reasoning + " | locator=" + best.reconstructedLocator,
                        LogLevel.INFO_GREEN);
                acceptHeal(driver, brokenLocator, best.element, best.score, best.reconstructedLocator, category);
                return HealOutcome.of(best.element, best.reconstructedLocator, best.score, 1);
            } else {
                Reporter.log("BaselineStore: Tier 1 best score=" + String.format("%.2f", best.score)
                        + " (below " + String.format("%.2f", acceptBar) + ") — falling through", LogLevel.DEBUG);
                HealingTelemetryStore.record(1, brokenLocator.toString(), null, best.score, false, null, category);
                return null;
            }
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
            if (switchedFrame) {
                try { driver.switchTo().defaultContent(); } catch (Exception ignored) {}
            }
        }
    }

    // ──────────────────────── Attribute Pre-Search (T1-C) ────────────────────────

    /**
     * Tries direct attribute lookups using the most stable stored attributes before
     * committing to a full DOM scan. Returns immediately if exactly one element is
     * found and scores >= the lookup threshold against any history fingerprint.
     */
    private record PreSearchLookup(By locator, String css, double threshold, boolean allowCorroboratedUnique) {}

    /** Per selector: the match count (-1 when the selector is invalid) and the element when it is the only match. */
    private static final String PRE_SEARCH_COUNT_SCRIPT =
            "return arguments[0].map(function(s){try{var r=document.querySelectorAll(s);"
            + "return [r.length, r.length===1?r[0]:null];}catch(e){return [-1,null];}});";

    private static WebElement tryAttributePreSearch(WebDriver driver, ElementFingerprint baseline,
                                                     List<ElementFingerprint> history) {
        // the same lookups, in the same priority order, as the sequential search below; one script counts them all
        // (one round trip instead of one per selector) and the unchanged per-hit test runs on each unique match in order
        java.util.List<PreSearchLookup> lookups = new java.util.ArrayList<>();
        for (String[] pair : namedTestAttrs(baseline)) {
            boolean allow = !"id".equals(pair[0]) || !Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId(pair[1]);
            String css = "[" + pair[0] + "='" + escapeAttr(pair[1]) + "']";
            lookups.add(new PreSearchLookup(By.cssSelector(css), css, PRE_SEARCH_EXACT_THRESHOLD, allow));
        }
        if (baseline.getDataTestId() != null) {
            String css = "[data-testid*='" + escapeAttr(baseline.getDataTestId()) + "']";
            lookups.add(new PreSearchLookup(By.cssSelector(css), css, PRE_SEARCH_FUZZY_THRESHOLD, false));
        }
        java.util.Map<String, String> customAttrs = baseline.getCustomDataAttrs();
        if (customAttrs != null) {
            for (java.util.Map.Entry<String, String> e : customAttrs.entrySet()) {
                String css = "[" + e.getKey() + "='" + escapeAttr(e.getValue()) + "']";
                lookups.add(new PreSearchLookup(By.cssSelector(css), css, PRE_SEARCH_EXACT_THRESHOLD, false));
            }
        }
        if (lookups.size() > 1 && driver instanceof org.openqa.selenium.JavascriptExecutor js) {
            List<?> rows = null;
            try {
                Object res = js.executeScript(PRE_SEARCH_COUNT_SCRIPT,
                        (Object) lookups.stream().map(PreSearchLookup::css).toArray(String[]::new));
                if (res instanceof List<?> l && l.size() == lookups.size()) rows = l;
            } catch (Exception ignored) { /* fall back to the sequential search */ }
            if (rows != null) {
                for (int i = 0; i < lookups.size(); i++) {
                    if (!(rows.get(i) instanceof List<?> row) || row.size() < 2) continue;
                    if (!(row.get(0) instanceof Number count) || count.intValue() != 1) continue;
                    if (!(row.get(1) instanceof WebElement only)) continue;
                    PreSearchLookup l = lookups.get(i);
                    WebElement found = evaluateUniqueHit(driver, l.locator(), only, history, l.threshold(), l.allowCorroboratedUnique());
                    if (found != null) return found;
                }
                return null;
            }
        }
        return tryAttributePreSearchSequential(driver, baseline, history);
    }

    private static WebElement tryAttributePreSearchSequential(WebDriver driver, ElementFingerprint baseline,
                                                               List<ElementFingerprint> history) {
        // Priority 1: stable test attributes — id, named test-ids + any custom data-* attrs
        for (String[] pair : namedTestAttrs(baseline)) {
            boolean allowCorroboratedUnique = !"id".equals(pair[0]) || !Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId(pair[1]);
            WebElement found = tryDirectLookup(driver,
                    By.cssSelector("[" + pair[0] + "='" + escapeAttr(pair[1]) + "']"),
                    history, PRE_SEARCH_EXACT_THRESHOLD, allowCorroboratedUnique);
            if (found != null) return found;
        }
        if (baseline.getDataTestId() != null) {
            // contains-match (*=) is intentional: tolerates value-suffix drift (e.g. "submit" still
            // matches "submit-v2") without falling through to a full DOM scan.
            WebElement found = tryDirectLookup(driver,
                    By.cssSelector("[data-testid*='" + escapeAttr(baseline.getDataTestId()) + "']"),
                    history, PRE_SEARCH_FUZZY_THRESHOLD, false);
            if (found != null) return found;
        }

        // Adaptive: any custom data-* attribute stored in the fingerprint (exact match)
        java.util.Map<String, String> custom = baseline.getCustomDataAttrs();
        if (custom != null) {
            for (java.util.Map.Entry<String, String> e : custom.entrySet()) {
                WebElement found = tryDirectLookup(driver,
                        By.cssSelector("[" + e.getKey() + "='" + escapeAttr(e.getValue()) + "']"),
                        history, PRE_SEARCH_EXACT_THRESHOLD, false);
                if (found != null) return found;
            }
        }

        return null;
    }

    private static java.util.List<String[]> namedTestAttrs(ElementFingerprint b) {
        java.util.List<String[]> pairs = new java.util.ArrayList<>();
        if (b.getId()         != null) pairs.add(new String[]{"id",          b.getId()});
        if (b.getDataTestId() != null) pairs.add(new String[]{"data-testid", b.getDataTestId()});
        if (b.getDataTest()   != null) pairs.add(new String[]{"data-test",   b.getDataTest()});
        if (b.getDataCy()     != null) pairs.add(new String[]{"data-cy",     b.getDataCy()});
        if (b.getDataQa()     != null) pairs.add(new String[]{"data-qa",     b.getDataQa()});
        return pairs;
    }

    private static WebElement tryDirectLookup(WebDriver driver, By locator,
                                              List<ElementFingerprint> history, double threshold,
                                              boolean allowCorroboratedUnique) {
        if (locator == null) return null;
        try {
            List<WebElement> results = driver.findElements(locator);
            if (results.size() == 1) return evaluateUniqueHit(driver, locator, results.get(0), history, threshold, allowCorroboratedUnique);
        } catch (Exception e) {
            Reporter.log("BaselineStore: tryDirectLookup skipped candidate: " + e.getClass().getSimpleName(), LogLevel.DEBUG);
        }
        return null;
    }

    /** The accept test of {@link #tryDirectLookup} for the single element a locator matched. */
    private static WebElement evaluateUniqueHit(WebDriver driver, By locator, WebElement candidate,
                                                List<ElementFingerprint> history, double threshold,
                                                boolean allowCorroboratedUnique) {
        try {
            {
                // Batch-fetch all attributes in ONE executeScript (was D×~17 per-element RTs).
                // Falls back to live getAttribute chain only when JS is unavailable (Appium native).
                java.util.List<java.util.Map<String, Object>> batch =
                        Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, java.util.List.of(candidate));
                if (batch != null && !batch.isEmpty() && batch.get(0) != null) {
                    java.util.Map<String, Object> attrs = batch.get(0);
                    if (Boolean.FALSE.equals(attrs.get("visible"))) return null;
                    double s = scoreBestHistory(attrs, structuralFrom(attrs), history);
                    boolean primaryTextContradict = hasPrimaryTokenTextContradiction(attrs, null, history);
                    boolean exactBarOk = s >= threshold && !primaryTextContradict;
                    if (exactBarOk || (allowCorroboratedUnique && s >= 0.45 && corroboratesUniqueLookup(attrs, null, history))) {
                        return candidate;
                    }
                } else if (batch != null) {
                    // batch ran but element[0] was stale — retry the locator once for a fresh reference
                    List<WebElement> retried = driver.findElements(locator);
                    if (retried.size() == 1) {
                        WebElement fresh = retried.get(0);
                        java.util.List<java.util.Map<String, Object>> rb =
                                Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, java.util.List.of(fresh));
                        if (rb != null && !rb.isEmpty() && rb.get(0) != null) {
                            java.util.Map<String, Object> ra = rb.get(0);
                            if (!Boolean.FALSE.equals(ra.get("visible"))) {
                                double s = scoreBestHistory(ra, structuralFrom(ra), history);
                                boolean primaryTextContradict = hasPrimaryTokenTextContradiction(ra, null, history);
                                boolean exactBarOk = s >= threshold && !primaryTextContradict;
                                if (exactBarOk || (allowCorroboratedUnique && s >= 0.45 && corroboratesUniqueLookup(ra, null, history))) {
                                    return fresh;
                                }
                            }
                        } else if (fresh.isDisplayed()) {
                            double s = scoreBestHistory(fresh, history);
                            boolean primaryTextContradict = hasPrimaryTokenTextContradiction(null, fresh, history);
                            boolean exactBarOk = s >= threshold && !primaryTextContradict;
                            if (exactBarOk || (allowCorroboratedUnique && s >= 0.45 && corroboratesUniqueLookup(null, fresh, history))) {
                                return fresh;
                            }
                        }
                    }
                } else if (candidate.isDisplayed()) {
                    double s = scoreBestHistory(candidate, history);
                    boolean primaryTextContradict = hasPrimaryTokenTextContradiction(null, candidate, history);
                    boolean exactBarOk = s >= threshold && !primaryTextContradict;
                    if (exactBarOk || (allowCorroboratedUnique && s >= 0.45 && corroboratesUniqueLookup(null, candidate, history))) {
                        return candidate;
                    }
                }
            }
        } catch (Exception e) {
            Reporter.log("BaselineStore: tryDirectLookup skipped candidate: " + e.getClass().getSimpleName(), LogLevel.DEBUG);
        }
        return null;
    }

    static boolean corroboratesUniqueLookup(Map<String, Object> attrs, WebElement el,
                                            List<ElementFingerprint> history) {
        String cTag = null, cType = null, cRole = null, cText = null, cAria = null, cPh = null, cName = null, cLabel = null, cValue = null;
        if (attrs != null) {
            cTag = asStr(attrs.get("tag"));
            cType = asStr(attrs.get("type"));
            cRole = asStr(attrs.get("role"));
            cText = asStr(attrs.get("text"));
            cAria = asStr(attrs.get("aria-label"));
            cPh = asStr(attrs.get("placeholder"));
            cName = asStr(attrs.get("name"));
            cLabel = asStr(attrs.get("label"));
            cValue = asStr(attrs.get("value"));
        } else if (el != null) {
            try { cTag = el.getTagName(); } catch (Exception ignored) {}
            try { cType = el.getAttribute("type"); } catch (Exception ignored) {}
            try { cRole = el.getAttribute("role"); } catch (Exception ignored) {}
            try { cText = el.getText(); } catch (Exception ignored) {}
            try { cAria = el.getAttribute("aria-label"); } catch (Exception ignored) {}
            try { cPh = el.getAttribute("placeholder"); } catch (Exception ignored) {}
            try { cName = el.getAttribute("name"); } catch (Exception ignored) {}
            try { cLabel = el.getAttribute("label"); } catch (Exception ignored) {}
            try { cValue = el.getAttribute("value"); } catch (Exception ignored) {}
        }
        boolean candEditable = isNonBlank(cTag) && ElementFingerprint.isEditableControl(cTag, cType, cRole);
        for (ElementFingerprint fp : history) {
            if (isNonBlank(fp.getTagName()) && isNonBlank(cTag)) {
                boolean baseEditable = ElementFingerprint.isEditableControl(fp.getTagName(), fp.getType(), fp.getRole());
                if (baseEditable != candEditable) continue;
            }
            boolean hasTextBaseline = isNonBlank(fp.getText()) || isNonBlank(fp.getAriaLabel())
                    || isNonBlank(fp.getPlaceholder()) || isNonBlank(fp.getLabel()) || isNonBlank(fp.getName());
            if (!hasTextBaseline) {
                double s = (attrs != null) ? fp.scoreSimilarity(attrs, structuralFrom(attrs)) : fp.scoreSimilarity(el);
                if (s >= 0.65) return true;
                continue;
            }
            // If baseline has visible text, forbid contradicting visible text (protects reused static SPA IDs);
            // for editable controls (<input>/<textarea>), input label/placeholder/aria-label/value are valid carriers.
            if (isNonBlank(fp.getText())) {
                boolean matched = cText != null
                        && ElementFingerprint.textsMatchCorroborating(fp.getText(), cText)
                        && !ElementFingerprint.hasLeadingPrimaryTokenContradiction(fp.getText(), cText);
                if (!matched && candEditable) {
                    matched = (cPh != null && ElementFingerprint.textsMatchCorroborating(fp.getText(), cPh))
                            || (cAria != null && ElementFingerprint.textsMatchCorroborating(fp.getText(), cAria))
                            || (cLabel != null && ElementFingerprint.textsMatchCorroborating(fp.getText(), cLabel))
                            || (cValue != null && ElementFingerprint.textsMatchCorroborating(fp.getText(), cValue));
                }
                if (!matched) {
                    continue;
                }
                return true;
            }
            if ((isNonBlank(fp.getAriaLabel()) && ElementFingerprint.textsMatchCorroborating(fp.getAriaLabel(), cAria))
                    || (isNonBlank(fp.getPlaceholder()) && ElementFingerprint.textsMatchCorroborating(fp.getPlaceholder(), cPh))
                    || (isNonBlank(fp.getLabel()) && ElementFingerprint.textsMatchCorroborating(fp.getLabel(), cLabel))
                    || (isNonBlank(fp.getName()) && fp.getName().equalsIgnoreCase(cName != null ? cName.trim() : ""))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPrimaryTokenTextContradiction(Map<String, Object> attrs, WebElement el,
                                                            List<ElementFingerprint> history) {
        if (history == null || history.isEmpty()) return false;
        String cText = attrs != null ? asStr(attrs.get("text")) : null;
        if (cText == null && el != null) {
            try { cText = el.getText(); } catch (Exception ignored) {}
        }
        if (cText == null || cText.isBlank()) return false;
        for (ElementFingerprint fp : history) {
            if (isNonBlank(fp.getText())
                    && !ElementFingerprint.hasLeadingPrimaryTokenContradiction(fp.getText(), cText)) {
                return false;
            }
        }
        for (ElementFingerprint fp : history) {
            if (isNonBlank(fp.getText())
                    && ElementFingerprint.hasLeadingPrimaryTokenContradiction(fp.getText(), cText)) {
                return true;
            }
        }
        return false;
    }

    // ──────────────────────── Single-Shot V8 Candidate Scoring (T1-V8) ────────────────────────

    public record Tier1ScanOutcome(
            Status status,
            WebElement element,
            By reconstructedLocator,
            double score,
            String reasoning,
            List<CandidateEvaluation> candidates
    ) {
        public enum Status { DECISIVE, AMBIGUOUS, FALLTHROUGH }

        public static Tier1ScanOutcome decisive(WebElement el, By loc, double score, String reasoning) {
            return new Tier1ScanOutcome(Status.DECISIVE, el, loc, score, reasoning, List.of());
        }

        public static Tier1ScanOutcome ambiguous(List<CandidateEvaluation> candidates) {
            return new Tier1ScanOutcome(Status.AMBIGUOUS, null, null, 0.0, "Ambiguous candidates handed off", candidates);
        }

        public static Tier1ScanOutcome fallthrough() {
            return new Tier1ScanOutcome(Status.FALLTHROUGH, null, null, 0.0, "No confident candidate", List.of());
        }
    }

    public record CandidateEvaluation(
            int poolIdx,
            Map<String, Object> attrs,
            double score,
            String reasoning
    ) {}

    /**
     * Tier-1 decisive-evidence rule over the unified {@link AttrBag}: a short-circuit heal is accepted only when at least
     * one baseline entry (any attribute key+value, plus the label / href / class surface) matches the winner AND matches
     * no other harvested candidate (document frequency == 1). Evidence shared by several candidates can never be decisive;
     * the unified Tier-2 scorer decides instead.
     */
    static boolean hasUniqueIdentityEvidence(ElementFingerprint b, Map<String, Object> winner,
                                             List<Map<String, Object>> pool) {
        if (b == null || winner == null || pool == null) return true;
        AttrBag evidence = AttrBag.withSurface(b.bag(), b.getText(), b.getHref(), b.getClassName());
        if (evidence.isEmpty()) return false;
        AttrBag winnerBag = candidateEvidenceBag(winner);
        List<AttrBag> poolBags = new ArrayList<>(pool.size());
        for (Map<String, Object> cand : pool) poolBags.add(cand == null ? AttrBag.EMPTY : candidateEvidenceBag(cand));
        for (Map.Entry<String, String> e : evidence.entries().entrySet()) {
            if (evidence.matchStrength(e.getKey(), e.getValue(), winnerBag) < 0.5) continue;
            int df = 0;
            for (AttrBag pb : poolBags) {
                if (evidence.matchStrength(e.getKey(), e.getValue(), pb) >= 0.5) df++;
            }
            if (df == 1) return true;
        }
        return false;
    }

    /** Scheme and host of an absolute href (dropped before the cold word pool reads the path); precompiled once. */
    private static final java.util.regex.Pattern HREF_ORIGIN = java.util.regex.Pattern.compile("^[a-z]+://[^/]+");

    private static AttrBag candidateEvidenceBag(Map<String, Object> attrs) {
        String own = asStr(attrs.get("class")), merged = asStr(attrs.get("merged-classes"));
        String cls = (merged == null || merged.isBlank()) ? own : (own == null ? merged : own + " " + merged);
        return AttrBag.withSurface(AttrBag.ofCandidate(attrs), asStr(attrs.get("text")), asStr(attrs.get("href")), cls);
    }

    static Tier1ScanOutcome evaluateHarvestedCandidates(
            WebDriver driver, ElementFingerprint baseline, List<ElementFingerprint> history,
            List<Map<String, Object>> harvestedPool, By brokenLocator, String actionType,
            String callerMethod, String fieldName, HealingHints hints) {

        if (harvestedPool == null || harvestedPool.isEmpty()) {
            return Tier1ScanOutcome.fallthrough();
        }

        // Case A: Cold Start (no baseline or history)
        if (baseline == null || history == null || history.isEmpty()) {
            List<CandidateEvaluation> scored = new ArrayList<>();
            // the broken locator parsed into target / container words (call-site names only when the locator names nothing)
            ColdIntent intent = ColdIntent.of(brokenLocator, actionType);
            java.util.Set<String> queryWords = new java.util.LinkedHashSet<>(intent.lexicalTokens());
            for (Map<String, Object> attrs : harvestedPool) {
                if (Boolean.FALSE.equals(attrs.get("visible"))) continue;
                int poolIdx = attrs.get("_poolIdx") instanceof Number n ? n.intValue() : -1;
                if (poolIdx < 0) continue;
                // the action cannot act on this element (typing into a read-only cell, selecting on a non-select, ...)
                if (Double.isInfinite(intent.adjustment(attrs))) continue;

                java.util.Set<String> candWords = new java.util.LinkedHashSet<>();
                for (Map.Entry<String, Object> e : attrs.entrySet()) {
                    String k = e.getKey();
                    if (!(e.getValue() instanceof String v) || v.isBlank()) continue;
                    boolean identity = switch (k) {
                        case "tag", "id", "name", "alt", "placeholder", "aria-label", "title", "label", "role", "value", "for",
                             "class", "href", "aria-labelledby-text", "ancestor-label", "accessible-name" -> true;
                        default -> k.startsWith("data-") || ("text".equals(k) && v.length() < 100);
                    };
                    if (!identity) continue;
                    if ("href".equals(k)) v = HREF_ORIGIN.matcher(v).replaceFirst("");
                    candWords.addAll(ColdIntent.words(v));
                }
                if (attrs.get("struct") instanceof Map<?, ?> st) {
                    if (st.get("lbl") instanceof String lbl) candWords.addAll(ColdIntent.words(lbl));
                    // the computed accessible name and role (shared accessibility module): a submit button's default name, a
                    // legend / caption, an icon's title, and the role a widget word in the locator names (link for a[href], ...)
                    if (st.get("axn") instanceof String axn) candWords.addAll(ColdIntent.words(axn));
                    String axr = ColdIntent.widgetRole(st);
                    if (axr != null) candWords.addAll(ColdIntent.words(axr));
                }
                double score = 0.0;
                if (!queryWords.isEmpty() && !candWords.isEmpty()) {
                    int hit = 0;
                    for (String w : queryWords) if (candWords.contains(w)) hit++;
                    double coverage = hit / (double) queryWords.size();
                    double jaccard = hit / (double) (queryWords.size() + candWords.size() - hit);
                    score = 0.7 * coverage + 0.3 * jaccard;
                }
                scored.add(new CandidateEvaluation(poolIdx, attrs, score, "cold-start-lexical"));
            }
            scored.sort((a, b) -> Double.compare(b.score(), a.score()));
            double topScore = scored.isEmpty() ? 0.0 : scored.get(0).score();
            if (hints != null) {
                if (topScore > 0.0) {
                    hints.setFromV8Pool(true);
                    int maxPool = Math.min(scored.size(), Math.max(30, AIConfigLoader.getOnnxMaxCandidates()));
                    for (int i = 0; i < maxPool; i++) {
                        CandidateEvaluation ce = scored.get(i);
                        hints.add(ce.poolIdx(), ce.attrs(),
                                HealingHints.compactLocatorFromAttrs(ce.attrs()), 0.0, ce.reasoning(), 1);
                    }
                } else {
                    // Zero lexical overlap on cold start (e.g. renamed locator or positional XPath):
                    // Populate candidate pool for Tier 2 embedding, but leave fromV8Pool = false
                    // so SemanticLocatorResolver (Tier 3) is NOT blocked if Tier 2 abstains!
                    hints.setFromV8Pool(false);
                    int maxPool = Math.min(scored.size(), 120);
                    for (int i = 0; i < maxPool; i++) {
                        CandidateEvaluation ce = scored.get(i);
                        hints.add(ce.poolIdx(), ce.attrs(),
                                HealingHints.compactLocatorFromAttrs(ce.attrs()), 0.0, ce.reasoning(), 1);
                    }
                }
            }
            return Tier1ScanOutcome.fallthrough();
        }

        // Case B: Warm Start (baseline exists)
        record RawEval(int poolIdx, Map<String, Object> attrs, ElementFingerprint.DetailedScore d,
                       double spatialBonus, String reasoning, boolean opposingContext) {}
        record RankedEval(CandidateEvaluation eval, double rankScore, double coreScore,
                          double landmarkBonus, double tieApplied, boolean opposingContext) {}

        String effectiveBaseLm = baseline.effectiveLandmark();
        List<RawEval> rawScored = new ArrayList<>();
        double maxCore = 0.0;
        for (Map<String, Object> attrs : harvestedPool) {
            if (Boolean.FALSE.equals(attrs.get("visible"))) continue;
            int poolIdx = attrs.get("_poolIdx") instanceof Number n ? n.intValue() : -1;
            if (poolIdx < 0) continue;

            ElementFingerprint.StructuralContext sc = structuralFrom(attrs);
            BestDetailResult bestDetail = scoreBestHistoryDetailed(attrs, sc, history);
            String reasoning = buildMatchReasoning(baseline, attrs, null);
            boolean oppCtx = ElementFingerprint.isOpposingSemanticLandmark(effectiveBaseLm, asStr(attrs.get("landmark")))
                    || ElementFingerprint.hasOpposingFormId(baseline, attrs)
                    || ElementFingerprint.hasGridAnchorContradiction(baseline, attrs);
            double coreWithSpatial = bestDetail.d().coreScore() + bestDetail.spatialBonus();
            if (coreWithSpatial > maxCore) maxCore = coreWithSpatial;
            rawScored.add(new RawEval(poolIdx, attrs, bestDetail.d(), bestDetail.spatialBonus(), reasoning, oppCtx));
        }

        // If visible pool was empty (every candidate was hidden), score non-visible candidates as fallback
        if (rawScored.isEmpty()) {
            for (Map<String, Object> attrs : harvestedPool) {
                int poolIdx = attrs.get("_poolIdx") instanceof Number n ? n.intValue() : -1;
                if (poolIdx < 0) continue;

                ElementFingerprint.StructuralContext sc = structuralFrom(attrs);
                BestDetailResult bestDetail = scoreBestHistoryDetailed(attrs, sc, history);
                String reasoning = buildMatchReasoning(baseline, attrs, null);
                boolean oppCtx = ElementFingerprint.isOpposingSemanticLandmark(effectiveBaseLm, asStr(attrs.get("landmark")))
                        || ElementFingerprint.hasOpposingFormId(baseline, attrs)
                        || ElementFingerprint.hasGridAnchorContradiction(baseline, attrs);
                double coreWithSpatial = bestDetail.d().coreScore() + bestDetail.spatialBonus();
                if (coreWithSpatial > maxCore) maxCore = coreWithSpatial;
                rawScored.add(new RawEval(poolIdx, attrs, bestDetail.d(), bestDetail.spatialBonus(), reasoning, oppCtx));
            }
        }

        if (rawScored.isEmpty()) {
            return Tier1ScanOutcome.fallthrough();
        }

        List<RankedEval> ranked = new ArrayList<>(rawScored.size());
        for (RawEval r : rawScored) {
            double coreWithSpatial = r.d.coreScore() + r.spatialBonus;
            boolean tieEligible = (maxCore - coreWithSpatial <= 0.05) && (r.d.rawBaseNorm() >= 0.70);
            double tieApplied = tieEligible ? r.d.tieBreakerBonus() : 0.0;
            double rankScore = coreWithSpatial + tieApplied;
            double clampedScore = Math.max(0.0, Math.min(1.0, rankScore));
            ranked.add(new RankedEval(
                    new CandidateEvaluation(r.poolIdx, r.attrs, clampedScore, r.reasoning),
                    rankScore, coreWithSpatial, r.d.landmarkBonus(), tieApplied, r.opposingContext));
        }

        // Learned-ranker modes only (linear stays byte-identical): candidates the structural score cannot separate (typically a long tail
        // tied at 0 when the label was rewritten or blanked) are ordered by identity/label token overlap instead of DOM order, so the
        // 160-slot shortlist keeps the ones that share any id/name/class/label/href token with the baseline.
        final Map<Integer, Double> tokenTie = Ellithium.core.ai.fusion.FusionRuntime.active() ? new HashMap<>() : null;
        if (tokenTie != null) {
            Set<String> bTok = identityTokens(baseline.getId(), baseline.getName(), baseline.getClassName(), baseline.getText(),
                    baseline.getAriaLabel(), baseline.getHref());
            for (RankedEval re : ranked) {
                Map<String, Object> at = re.eval().attrs();
                Set<String> cTok = identityTokens(asStr(at.get("id")), asStr(at.get("name")), asStr(at.get("class")), asStr(at.get("text")),
                        asStr(at.get("aria-label")), asStr(at.get("href")));
                int inter = 0;
                for (String t : bTok) if (cTok.contains(t)) inter++;
                int union = bTok.size() + cTok.size() - inter;
                tokenTie.put(re.eval().poolIdx(), union == 0 ? 0.0 : (double) inter / union);
            }
        }
        ranked.sort((a, b) -> {
            int cmp = Double.compare(b.rankScore, a.rankScore);
            if (cmp != 0) return cmp;
            cmp = Double.compare(b.coreScore, a.coreScore);
            if (cmp != 0) return cmp;
            boolean am = baseline.dupOrdinalMatches(a.eval().attrs()), bm = baseline.dupOrdinalMatches(b.eval().attrs());
            if (am != bm) return am ? -1 : 1;
            if (tokenTie != null) {
                cmp = Double.compare(tokenTie.getOrDefault(b.eval().poolIdx(), 0.0), tokenTie.getOrDefault(a.eval().poolIdx(), 0.0));
                if (cmp != 0) return cmp;
            }
            return Integer.compare(a.eval().poolIdx(), b.eval().poolIdx());
        });

        List<CandidateEvaluation> scored = new ArrayList<>(ranked.size());
        for (RankedEval re : ranked) scored.add(re.eval());

        RankedEval top1 = ranked.get(0);
        RankedEval top2 = ranked.size() > 1 ? ranked.get(1) : null;
        double s1 = top1.eval().score();
        double unclampedMargin = (top2 == null) ? top1.rankScore() : (top1.rankScore() - top2.rankScore());
        double ctxDelta = (top2 == null) ? 0.0
                : ((top1.landmarkBonus() + top1.tieApplied()) - (top2.landmarkBonus() + top2.tieApplied()));

        // Dual-Condition Margin Gate: clamped s1 >= 0.85 AND (unclamped margin >= 0.12 OR context-broken tie >= 0.08)
        boolean marginOk = (top2 == null)
                || (unclampedMargin >= 0.12)
                || (top1.coreScore() >= 0.85 && unclampedMargin >= 0.08 && ctxDelta >= 0.05);

        boolean allowDecisive = !top1.opposingContext()
                && !hasPrimaryTokenTextContradiction(top1.eval().attrs(), null, history);
        if (allowDecisive && !baseline.hasDistinguishingIdentity()) {
            String bTag = baseline.getTagName();
            if (bTag != null && !bTag.isBlank()) {
                int sameTagCount = 0;
                for (RawEval r : rawScored) {
                    if (bTag.equalsIgnoreCase(asStr(r.attrs().get("tag"))) && ++sameTagCount >= 2) {
                        allowDecisive = false;
                        break;
                    }
                }
            }
        }
        if (allowDecisive && top2 != null) {
            String t1Text = asStr(top1.eval().attrs() != null ? top1.eval().attrs().get("text") : null);
            String t2Text = asStr(top2.eval().attrs() != null ? top2.eval().attrs().get("text") : null);
            if (t1Text != null && !t1Text.isBlank()
                    && ElementFingerprint.textsEqualNormalizedIgnoreCase(t1Text, t2Text)
                    && Math.abs(top1.coreScore() - top2.coreScore()) <= 0.02
                    && Math.abs(ctxDelta) < 0.03) {
                allowDecisive = false;
            }
        }
        if (allowDecisive && top1.landmarkBonus() == 0.0 && top1.tieApplied() == 0.0) {
            String t1Text = asStr(top1.eval().attrs() != null ? top1.eval().attrs().get("text") : null);
            if (t1Text != null && !t1Text.isBlank()) {
                for (int ri = 1; ri < ranked.size(); ri++) {
                    RankedEval other = ranked.get(ri);
                    if (other.landmarkBonus() > 0.0 || other.tieApplied() >= 0.03) {
                        String otherText = asStr(other.eval().attrs() != null ? other.eval().attrs().get("text") : null);
                        if (ElementFingerprint.textsEqualNormalizedIgnoreCase(t1Text, otherText)) {
                            allowDecisive = false;
                            break;
                        }
                    }
                }
            }
        }

        // a same-text twin in another page region (header vs footer, nav vs main, ...) never auto-commits at Tier 1: Tier 2 decides
        if (allowDecisive && top1.eval().attrs() != null
                && crossRegionTwin(effectiveBaseLm, baseline.getText(), asStr(top1.eval().attrs().get("landmark")), asStr(top1.eval().attrs().get("text")))) {
            allowDecisive = false;
        }

        // hasUniqueIdentityEvidence() is deliberately not a gate: requiring df == 1 removed correct Tier-1 accepts. It is a ranker feature only.

        boolean semanticOnly = AIConfigLoader.isSemanticOnlyScoring();
        if (!semanticOnly && s1 >= 0.85 && marginOk && allowDecisive) {
            WebElement bestEl = resolveLivePoolCandidate(driver, top1.eval().poolIdx(), top1.eval().attrs(), null);
            if (bestEl != null) {
                By loc = HealedLocatorBuilder.build(driver, bestEl, baseline);
                if (loc == null && !isLiveElement(bestEl)) {
                    bestEl = resolveLivePoolCandidate(driver, -1, top1.eval().attrs(), null);
                    if (bestEl != null) loc = HealedLocatorBuilder.build(driver, bestEl, baseline);
                }
                loc = ensureUniqueWebLocator(driver, bestEl, loc);
                if (loc == null && bestEl != null && !isLiveElement(bestEl)) {
                    WebElement recovered = resolveLivePoolCandidate(driver, -1, top1.eval().attrs(), null);
                    if (recovered != null) {
                        bestEl = recovered;
                        loc = ensureUniqueWebLocator(driver, bestEl,
                                HealingHints.compactLocatorFromAttrs(top1.eval().attrs()));
                    }
                }
                if (bestEl != null && loc != null && isLiveElement(bestEl)) {
                    return Tier1ScanOutcome.decisive(bestEl, loc, s1, top1.eval().reasoning());
                }
            }
        }

        // If not decisive, hand off top VON-deduped candidates to Tier 2 shortlist:
        if (hints != null) {
            hints.setFromV8Pool(true);
            int limit = semanticOnly ? scored.size() : 160;
            int count = 0;
            for (CandidateEvaluation ce : scored) {
                if (count++ >= limit) break;
                hints.add(ce.poolIdx(), ce.attrs(),
                        HealingHints.compactLocatorFromAttrs(ce.attrs()),
                        semanticOnly ? 0.0 : ce.score(), ce.reasoning(), 1);
            }
        }
        return Tier1ScanOutcome.ambiguous(scored);
    }

    static boolean isLiveElement(WebElement el) {
        if (el == null) return false;
        try {
            el.isEnabled();
            return true;
        } catch (org.openqa.selenium.StaleElementReferenceException stale) {
            return false;
        } catch (Exception other) {
            return true;
        }
    }

    /**
     * Resolves a V8 pool candidate cleanly and recovers from mid-heal SPA re-renders ONLY when
     * the candidate's compact locator uniquely resolves to a single live DOM element.
     */
    static WebElement resolveLivePoolCandidate(WebDriver driver, int poolIdx,
                                               Map<String, Object> attrs, WebElement fallbackEl) {
        WebElement el = (poolIdx >= 0)
                ? Ellithium.core.ai.dom.CandidateAttributeBatcher.getFromPool(driver, poolIdx)
                : fallbackEl;
        if (isLiveElement(el)) return el;
        if (driver == null || attrs == null || attrs.isEmpty()) return null;
        By compact = HealingHints.compactLocatorFromAttrs(attrs);
        if (compact == null) return null;
        try {
            List<WebElement> found = driver.findElements(compact);
            if (found.size() == 1 && isLiveElement(found.get(0))) {
                return found.get(0);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private record BestDetailResult(ElementFingerprint.DetailedScore d, double spatialBonus) {}

    private static BestDetailResult scoreBestHistoryDetailed(Map<String, Object> attrs,
                                                             ElementFingerprint.StructuralContext sc,
                                                             List<ElementFingerprint> history) {
        ElementFingerprint.DetailedScore bestD = new ElementFingerprint.DetailedScore(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        double bestKey = -1.0;
        for (ElementFingerprint fp : history) {
            try {
                ElementFingerprint.DetailedScore d = fp.scoreSimilarityDetailed(attrs, sc);
                double key = d.unclampedScore();
                if (key > bestKey) {
                    bestKey = key;
                    bestD = d;
                }
            } catch (Exception ignored) {}
        }
        return new BestDetailResult(bestD, 0.0);
    }

    // ──────────────────────── Tag-Narrowed DOM Scan (T1-D) ────────────────────────

    /**
     * Scans DOM for the best-matching element. Uses tag-narrowed candidate collection
     * (when tagName is known), visibility filter, and early termination at score >= 0.90.
     * Scores each candidate against ALL history fingerprints and takes the maximum.
     */
    static ScoredCandidate findBestMatch(WebDriver driver, ElementFingerprint baseline,
                                         List<ElementFingerprint> history) {
        List<WebElement> candidates = collectCandidates(driver, baseline);
        if (candidates.isEmpty()) return null;

        List<Map<String, Object>> attrsBatch =
                Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, candidates);

        // Batch failed (Appium native / blocked JS): each candidate now costs ~12 WebDriver
        // round-trips, so cap the scan hard to keep the heal bounded.
        int scanLimit = (attrsBatch == null)
                ? Math.min(candidates.size(), T1_FALLBACK_SCAN_LIMIT)
                : candidates.size();

        WebElement bestEl = null;
        Map<String, Object> bestAttrs = null;
        double bestScore = -1.0;

        for (int i = 0; i < scanLimit; i++) {
            WebElement candidate = candidates.get(i);
            try {
                Map<String, Object> attrs = (attrsBatch != null && i < attrsBatch.size()) ? attrsBatch.get(i) : null;
                // Element was stale when the batch JS ran — skip; don't cascade to isDisplayed().
                if (attrsBatch != null && attrs == null) continue;
                if (attrs != null) {
                    if (Boolean.FALSE.equals(attrs.get("visible"))) continue;
                } else {
                    if (!candidate.isDisplayed()) continue;
                }

                double score = (attrs != null)
                        ? scoreBestHistory(attrs, structuralFrom(attrs), history)
                        : scoreBestHistory(candidate, null, history);

                if (bestEl == null || score > bestScore) {
                    bestEl = candidate;
                    bestAttrs = attrs;
                    bestScore = score;
                }
            } catch (Exception e) {
                Reporter.log("BaselineStore: skipped candidate during scoring: " + e.getClass().getSimpleName(), LogLevel.DEBUG);
            }
        }

        if (bestEl == null) return null;
        By locator = HealedLocatorBuilder.build(driver, bestEl, baseline);
        if (locator == null) locator = ElementFingerprint.reconstructLocator(bestEl);
        if (locator == null) return null;
        return new ScoredCandidate(bestEl, locator, bestScore, buildMatchReasoning(baseline, bestAttrs, bestEl));
    }

    private static ElementFingerprint.StructuralContext structuralFrom(Map<String, Object> attrs) {
        if (attrs == null) return null;
        Object pt = attrs.get("parent-tag");
        if (pt == null && attrs.get("child-index") == null) return null;
        int ci = attrs.get("child-index") instanceof Number n ? n.intValue() : -1;
        return new ElementFingerprint.StructuralContext(
                pt != null ? pt.toString() : null, ci,
                asStr(attrs.get("prev-sib")), asStr(attrs.get("next-sib")));
    }

    private static String asStr(Object o) { return o != null ? o.toString() : null; }

    /** Lower-case word tokens (camelCase split, length >= 2, no pure digits) with a light plural fold, from id/name/class/label/href. */
    static Set<String> identityTokens(String... parts) {
        Set<String> out = new HashSet<>();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            String spaced = CAMEL_BOUNDARY.matcher(p).replaceAll("$1 $2").toLowerCase(Locale.ROOT);
            for (String t : NON_ALNUM_RUN.split(spaced)) {
                if (t.length() < 2 || t.chars().allMatch(Character::isDigit)) continue;
                out.add(t.length() > 3 && t.endsWith("s") && !t.endsWith("ss") ? t.substring(0, t.length() - 1) : t);
            }
        }
        return out;
    }

    private static double scoreBestHistory(Map<String, Object> attrs,
                                           ElementFingerprint.StructuralContext sc,
                                           List<ElementFingerprint> history) {
        double max = 0.0;
        for (ElementFingerprint fp : history) {
            try {
                double s = fp.scoreSimilarity(attrs, sc);
                if (s > max) max = s;
            } catch (Exception ignored) {}
        }
        return max;
    }


    /**
     * Collects candidate WebElements. Prefers tag-narrowed collection when tagName is known,
     * falling back to the broad interactive-elements selector.
     */
    private static final int T1_HARD_CANDIDATE_LIMIT = 500;
    private static final int T1_FALLBACK_SCAN_LIMIT = 15;

    private static final String SHADOW_CANDIDATE_SELECTOR = Ellithium.core.ai.internal.ControlVocabulary.SHADOW_CANDIDATE_CSS;

    private static final String SHADOW_DOM_SCRIPT =
            "var sel=arguments[0],lim=arguments[1],out=[];"
            + "function walk(root){"
            + " if(out.length>=lim)return;"
            + " var els=root.querySelectorAll(sel);"
            + " for(var i=0;i<els.length&&out.length<lim;i++) out.push(els[i]);"
            + " var all=root.querySelectorAll('*');"
            + " for(var j=0;j<all.length&&out.length<lim;j++) if(all[j].shadowRoot) walk(all[j].shadowRoot);"
            + "}"
            + "walk(document); return out;";

    private static List<WebElement> collectCandidates(WebDriver driver, ElementFingerprint baseline) {
        java.util.LinkedHashSet<WebElement> seen = new java.util.LinkedHashSet<>();

        if (isNonBlank(baseline.getTagName())) {
            try {
                driver.findElements(By.tagName(baseline.getTagName())).forEach(seen::add);
            } catch (Exception ignored) {}
        }

        if (seen.isEmpty()) {
            try {
                driver.findElements(By.cssSelector(
                        "input, button, select, textarea, a, form, label, "
                        + "[role='button'], [role='link'], [role='textbox'], [role='checkbox'], "
                        + "[role='radio'], [role='tab'], [role='menuitem'], [data-testid]"))
                        .forEach(seen::add);
            } catch (Exception e) {
                try {
                    driver.findElements(By.xpath(
                            "//*[self::input or self::button or self::select or self::textarea "
                            + "or self::a or self::form or self::label]")).forEach(seen::add);
                } catch (Exception ex) {
                    Reporter.log("BaselineStore: Failed to query DOM: " + ex.getMessage(), LogLevel.WARN);
                }
            }
        }

        if (seen.size() < T1_HARD_CANDIDATE_LIMIT && driver instanceof org.openqa.selenium.JavascriptExecutor js) {
            try {
                Object res = js.executeScript(SHADOW_DOM_SCRIPT, SHADOW_CANDIDATE_SELECTOR,
                        T1_HARD_CANDIDATE_LIMIT - seen.size());
                if (res instanceof List<?> rows) {
                    for (Object o : rows) if (o instanceof WebElement w) seen.add(w);
                }
            } catch (Exception ignored) {}
        }

        if (seen.size() > T1_HARD_CANDIDATE_LIMIT) {
            Reporter.log("BaselineStore: capped " + seen.size() + " candidates to "
                    + T1_HARD_CANDIDATE_LIMIT + " (heavy DOM)", LogLevel.DEBUG);
            List<WebElement> list = new ArrayList<>(seen);
            return list.subList(0, T1_HARD_CANDIDATE_LIMIT);
        }
        return new ArrayList<>(seen);
    }

    /** Scores a candidate against ALL history fingerprints (no structural context). */
    private static double scoreBestHistory(WebElement candidate, List<ElementFingerprint> history) {
        return scoreBestHistory(candidate, null, history);
    }

    /**
     * Scores a candidate against ALL history fingerprints and returns the maximum score, optionally
     * using the candidate's structural context (parent/sibling/position) to reward layout matches.
     */
    private static double scoreBestHistory(WebElement candidate,
                                           ElementFingerprint.StructuralContext sc,
                                           List<ElementFingerprint> history) {
        double max = 0.0;
        for (ElementFingerprint fp : history) {
            try {
                double s = fp.scoreSimilarity(candidate, sc);
                if (s > max) max = s;
            } catch (Exception ignored) {}
        }
        return max;
    }

    // ──────────────────────── Accept Heal Helper ────────────────────────

    /** Ensures a reconstructed Tier-1 locator uniquely resolves {@code target} in the live DOM (falls back to __ellPath). */
    static By ensureUniqueWebLocator(WebDriver driver, WebElement target, By candidate) {
        if (driver == null || target == null) return candidate;
        // only a Mockito unit-test driver skips the uniqueness check: a dynamic-proxy driver wrapper is a real driver (it used to be
        // treated as a mock, so its reconstructed locators were never validated as unique)
        boolean mock = driver.getClass().getName().contains("Mockito");
        if (candidate != null && !(candidate instanceof By.ByTagName)) {
            if (mock) return candidate;
            try {
                List<WebElement> hits = driver.findElements(candidate);
                if (hits != null && hits.size() == 1 && hits.get(0).equals(target)) {
                    return candidate;
                }
            } catch (Exception ignored) {}
        }
        if (driver instanceof org.openqa.selenium.JavascriptExecutor js) {
            try {
                Object rawCss = js.executeScript(
                        Ellithium.core.ai.locators.LocatorTechniques.STRUCTURAL_PATH_FN
                        + " return __ellPath(arguments[0]);", target);
                if (rawCss instanceof String css && !css.isBlank()) {
                    By cssBy = By.cssSelector(css);
                    List<WebElement> check = driver.findElements(cssBy);
                    if (check != null && check.size() == 1 && check.get(0).equals(target)) {
                        return cssBy;
                    }
                }
            } catch (Exception ignored) {}
        }
        if (candidate != null && !(candidate instanceof By.ByTagName)) return candidate;
        if (isLiveElement(target)) {
            By fallback = ElementFingerprint.reconstructLocator(target);
            if (fallback != null && !(fallback instanceof By.ByTagName)) return fallback;
        }
        return candidate;
    }

    /**
     * Records telemetry for a Tier 1 candidate this method accepted. Baseline persistence,
     * source-patch queuing, and the healing-report entry are deliberately NOT done here — Tier 1
     * no longer self-persists ({@link Ellithium.core.ai.spi.Tier1AlgorithmicHealer#persistsOwnHeal()}
     * is {@code false}); {@link HealingOrchestrator} performs all of that, uniformly for every tier,
     * only after its own {@code resolveInteractiveElement}/stale-guard checks confirm this candidate
     * is actually usable — so a candidate this method accepts but the orchestrator later rejects
     * (e.g. a non-interactive container for a click action) never gets a baseline persisted or a
     * source patch queued for a heal that was never used.
     */
    private static void acceptHeal(WebDriver driver, By brokenLocator, WebElement healed,
                                    double score, By reconstructedLocator, String category) {
        // the harvest path already built this element's locator and checked it unique (HealedLocatorBuilder.build +
        // ensureUniqueWebLocator): reuse it instead of repeating those round trips just for the telemetry string
        By bestLocator = reconstructedLocator;
        if (bestLocator == null) {
            By built = HealedLocatorBuilder.build(driver, healed, null);
            bestLocator = ensureUniqueWebLocator(driver, healed, built);
            if (bestLocator == null) bestLocator = ElementFingerprint.reconstructLocator(healed);
        }
        String locatorStr = bestLocator != null ? bestLocator.toString() : brokenLocator.toString();

        HealingTelemetryStore.record(1, brokenLocator.toString(), locatorStr, score, true, null, category);
    }

    // ──────────────────────── Reasoning ────────────────────────

    private static String buildMatchReasoning(ElementFingerprint baseline,
                                               Map<String, Object> attrs, WebElement candidate) {
        StringBuilder sb = new StringBuilder("Matched by:");
        try {
            String cid    = attrs != null ? asStr(attrs.get("id"))          : candidate.getAttribute("id");
            String cn     = attrs != null ? asStr(attrs.get("name"))        : candidate.getAttribute("name");
            String cal    = attrs != null ? asStr(attrs.get("aria-label"))  : candidate.getAttribute("aria-label");
            String cdt    = attrs != null ? asStr(attrs.get("data-testid")) : candidate.getAttribute("data-testid");
            String cph    = attrs != null ? asStr(attrs.get("placeholder")) : candidate.getAttribute("placeholder");
            String ct     = attrs != null ? asStr(attrs.get("tag"))         : candidate.getTagName();
            String txt    = attrs != null ? asStr(attrs.get("text"))        : candidate.getText();
            if (cid  != null && cid.equals(baseline.getId()))               sb.append(" id='").append(cid).append("'");
            if (cn   != null && cn.equals(baseline.getName()))              sb.append(" name='").append(cn).append("'");
            if (cal  != null && cal.equals(baseline.getAriaLabel()))        sb.append(" aria-label='").append(cal).append("'");
            if (cdt  != null && cdt.equals(baseline.getDataTestId()))       sb.append(" data-testid='").append(cdt).append("'");
            if (cph  != null && cph.equals(baseline.getPlaceholder()))      sb.append(" placeholder='").append(cph).append("'");
            if (ct   != null && ct.equalsIgnoreCase(baseline.getTagName())) sb.append(" tag='").append(ct).append("'");
            if (txt  != null && baseline.getText() != null && txt.contains(baseline.getText())) sb.append(" text(partial)");
        } catch (Exception ignored) {}
        return sb.toString();
    }

    // ──────────────────────── Result Model ────────────────────────

    static class ScoredCandidate {
        final WebElement element;
        final By reconstructedLocator;
        final double score;
        final String reasoning;

        ScoredCandidate(WebElement element, By reconstructedLocator, double score, String reasoning) {
            this.element = element;
            this.reconstructedLocator = reconstructedLocator;
            this.score = score;
            this.reasoning = reasoning;
        }
    }

    // ──────────────────────── Persistence ────────────────────────

    private static void ensureLoaded() {
        if (loaded) return;
        synchronized (LOCK) {
            if (loaded) return;
            if (!isDiskDisabled()) {
                loadFromDisk();
            }
            loaded = true;
        }
    }

    public static void preWarmAsync() {
        if (loaded) return;
        Thread.ofVirtual().name("ellithium-baseline-prewarm").start(BaselineStore::ensureLoaded);
    }

    private static List<ElementFingerprint> pruneStale(List<ElementFingerprint> fps) {
        int ttlDays = AIConfigLoader.getBaselineTtlDays();
        if (ttlDays <= 0) return fps;   // 0/negative disables expiry
        long cutoff = System.currentTimeMillis() - ttlDays * 86_400_000L;
        List<ElementFingerprint> fresh = new ArrayList<>(fps.size());
        for (ElementFingerprint fp : fps) {
            if (fp.getLastSeenEpoch() <= 0 || fp.getLastSeenEpoch() >= cutoff) fresh.add(fp);
        }
        return fresh;
    }

    /**
     * Loads one stored entry with secrets removed: a key whose page part carries a secret fragment (written before page keys were
     * redacted) is re-keyed and its old key reported in {@code secretKeys}; a stored page URL with secret parameters is redacted. Either
     * change marks the entry dirty, so the redacted copy replaces the old one on the next persist. Entries without secrets are loaded as
     * they are.
     */
    private static void putRedacted(String key, List<ElementFingerprint> fps, List<String> secretKeys) {
        String safeKey = redactKey(key);
        boolean changed = !safeKey.equals(key);
        for (ElementFingerprint fp : fps) changed |= fp.redactPageUrl();
        baselines.merge(safeKey, List.copyOf(fps), BaselineStore::mergeHistories);
        if (changed) dirtyKeys.add(safeKey);
        if (!safeKey.equals(key)) secretKeys.add(key);
    }

    /**
     * Two stored histories that land on one key after redaction: oldest to newest by last-seen time (stable for equal times), keeping
     * the newest {@link #MAX_HISTORY}, the bound every captured history has.
     */
    static List<ElementFingerprint> mergeHistories(List<ElementFingerprint> a, List<ElementFingerprint> b) {
        List<ElementFingerprint> both = new ArrayList<>(a);
        both.addAll(b);
        both.sort(java.util.Comparator.comparingLong(ElementFingerprint::getLastSeenEpoch));
        return List.copyOf(both.subList(Math.max(0, both.size() - MAX_HISTORY), both.size()));
    }

    /** A stored key (page context + "##" + locator) with a secret-bearing fragment removed from its page part. */
    static String redactKey(String key) {
        int sep = key.indexOf("##");
        if (sep < 0) return key;
        // the same derivation as a live page key (idempotent on keys written by this version)
        return AISelfHealer.pageContextOfUrl(key.substring(0, sep)) + key.substring(sep);
    }

    private static void loadFromDisk() {
        if (isDiskDisabled()) return;
        boolean loadedFromSqlite = false;
        if (!SQLITE.isEmpty()) {
            Map<String, List<ElementFingerprint>> fromDb = SQLITE.loadAll();
            if (isDiskDisabled()) return;
            if (!fromDb.isEmpty()) {
                int evicted = 0;
                List<String> secretKeys = new ArrayList<>();
                for (Map.Entry<String, List<ElementFingerprint>> entry : fromDb.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) continue;
                    List<ElementFingerprint> fresh = pruneStale(entry.getValue());
                    evicted += entry.getValue().size() - fresh.size();
                    if (fresh.isEmpty()) continue;
                    putRedacted(entry.getKey(), fresh, secretKeys);
                }
                for (String old : secretKeys) SQLITE.delete(old);   // rows written before keys were redacted
                loadedFromSqlite = true;
                Reporter.log("BaselineStore: " + baselines.size() + " locators loaded from SQLite"
                        + (evicted > 0 ? " (" + evicted + " expired pruned)" : ""), LogLevel.INFO_BLUE);
            }
        }

        if (!loadedFromSqlite && !isDiskDisabled()) {
            Path path = Paths.get(BASELINE_FILE);
            if (Files.exists(path)) {
                try (Reader reader = Files.newBufferedReader(path, java.nio.charset.StandardCharsets.UTF_8)) {
                    JsonElement root = JsonParser.parseReader(reader);

                    if (root.isJsonArray()) {
                        // ── Backward compat: old flat List<ElementFingerprint> format ──
                        Type listType = new TypeToken<List<ElementFingerprint>>() {}.getType();
                        List<ElementFingerprint> list = GSON.fromJson(root, listType);
                        if (list != null) {
                            for (ElementFingerprint fp : list) {
                                if (fp.getLocatorKey() != null) {
                                    baselines.put(fp.getLocatorKey(), List.of(fp));
                                }
                            }
                        }
                    } else if (root.isJsonObject()) {
                        // ── Current format: Map<String, List<ElementFingerprint>> ──
                        Type mapType = new TypeToken<Map<String, List<ElementFingerprint>>>() {}.getType();
                        Map<String, List<ElementFingerprint>> map = GSON.fromJson(root, mapType);
                        if (map != null) {
                            int evicted = 0;
                            for (Map.Entry<String, List<ElementFingerprint>> entry : map.entrySet()) {
                                if (entry.getKey() == null || entry.getValue() == null) continue;
                                List<ElementFingerprint> fresh = pruneStale(entry.getValue());
                                evicted += entry.getValue().size() - fresh.size();
                                if (fresh.isEmpty()) continue;
                                putRedacted(entry.getKey(), fresh, new ArrayList<>());
                            }
                        }
                    }
                    if (!baselines.isEmpty()) {
                        Reporter.log("BaselineStore: Migrated " + baselines.size()
                                + " locators from JSON to SQLite database", LogLevel.INFO_BLUE);
                        SQLITE.upsertBatch(baselines);
                    }
                } catch (Exception e) {
                    Reporter.log("BaselineStore: Failed to load baselines from JSON (non-fatal): " + e.getMessage(), LogLevel.WARN);
                }
            }
        }
        pruneByCount();
    }

    private static void pruneByCount() {
        int max = AIConfigLoader.getBaselineMaxLocators();
        if (max <= 0 || baselines.size() <= max) return;
        int toEvict = baselines.size() - max;
        List<String> evictedKeys = baselines.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e ->
                        e.getValue().stream()
                                .mapToLong(ElementFingerprint::getLastSeenEpoch)
                                .max().orElse(0L)))
                .limit(toEvict)
                .map(Map.Entry::getKey)
                .toList();
        for (String k : evictedKeys) {
            baselines.remove(k);
            dirtyKeys.remove(k);
            if (!isDiskDisabled()) {
                SQLITE.delete(k);
            }
        }
        if (!isDiskDisabled()) {
            SQLITE.pruneByCount(max);
        }
        Reporter.log("BaselineStore: count-pruned " + toEvict + " oldest locators (max=" + max + ")", LogLevel.DEBUG);
    }

    // Single shared daemon writer (was: a NEW Thread per capture → hundreds of threads + O(N^2)
    // re-serialization across a suite). Captures now schedule one debounced, coalesced write.
    private static volatile java.util.concurrent.ScheduledExecutorService SAVE_EXECUTOR =
            newSaveExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean saveScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long SAVE_DEBOUNCE_MS = 1000;

    private static java.util.concurrent.ScheduledExecutorService newSaveExecutor() {
        return java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r ->
                Thread.ofPlatform().daemon(true).name("baseline-store-save").unstarted(r));
    }

    static {
        Runtime.getRuntime().addShutdownHook(
                Thread.ofPlatform().daemon(false).name("baseline-store-shutdown").unstarted(
                        () -> SAVE_EXECUTOR.shutdown()));
    }

    /**
     * Schedules a single coalesced disk write. Many capture() calls within the debounce window
     * collapse into ONE serialization on a shared daemon thread (final state is always persisted by
     * {@link #flush()} at suite end). Replaces the previous thread-per-capture full re-serialization.
     */
    private static void saveToDiskAsync() {
        if (isDiskDisabled()) return;
        if (saveScheduled.compareAndSet(false, true)) {
            try {
                // read the volatile executor without LOCK: the writer holds LOCK for a whole serialisation, and a
                // test thread must not wait for it just to schedule the next write; lock only to replace a shut-down one
                java.util.concurrent.ScheduledExecutorService exec = SAVE_EXECUTOR;
                if (exec.isShutdown()) {
                    synchronized (LOCK) {
                        if (SAVE_EXECUTOR.isShutdown()) {
                            SAVE_EXECUTOR = newSaveExecutor();
                        }
                        exec = SAVE_EXECUTOR;
                    }
                }
                exec.schedule(() -> {
                    saveScheduled.set(false);
                    writeToDisk();
                }, SAVE_DEBOUNCE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                saveScheduled.set(false);
            }
        }
    }

    /** @return false when the SQLite write failed; its keys are dirty again so the next write retries them */
    private static boolean syncDirtyToSqlite() {
        if (dirtyKeys.isEmpty()) return true;
        java.util.Set<String> keysToWrite = new java.util.HashSet<>(dirtyKeys);
        dirtyKeys.removeAll(keysToWrite);
        Map<String, List<ElementFingerprint>> batch = new LinkedHashMap<>();
        for (String key : keysToWrite) {
            List<ElementFingerprint> fps = baselines.get(key);
            if (fps != null) {
                batch.put(key, fps);
            }
        }
        if (!batch.isEmpty() && !SQLITE.upsertBatch(batch)) {
            dirtyKeys.addAll(keysToWrite);   // was dropped: a busy / locked / full database lost these updates
            return false;
        }
        return true;
    }

    /**
     * Debounced save: writes only the changed locators to SQLite (the store {@link #loadFromDisk()} reads first). The
     * whole-map JSON mirror is written by {@link #flush()} at suite end, and here only while SQLite cannot be written,
     * so the run's baselines still reach disk (was: the whole map pretty-printed to JSON on every save).
     */
    private static void writeToDisk() {
        if (isDiskDisabled()) return;
        synchronized (LOCK) {
            try {
                pruneByCount();
                if (!syncDirtyToSqlite()) persist(new LinkedHashMap<>(baselines));
            } catch (Exception ignored) {}
        }
    }

    private static void persist(Map<String, List<ElementFingerprint>> out) throws IOException {
        Path path = Paths.get(BASELINE_FILE);
        Files.createDirectories(path.getParent());
        // parallel forks rewrite the same mirror: take turns on the lock file, replace the file in one move (UTF-8)
        String json = GSON.toJson(out);
        Ellithium.core.ai.internal.AtomicFiles.withFileLock(path.getParent().resolve("healing-baselines.lock"), () -> {
            Ellithium.core.ai.internal.AtomicFiles.writeString(path, json);
            return null;
        });
    }

    public static void flush() {
        if (isDiskDisabled()) return;
        synchronized (LOCK) {
            try {
                syncDirtyToSqlite();
                if (!baselines.isEmpty() && SQLITE.isEmpty()) {
                    SQLITE.upsertBatch(baselines);
                }
                persist(new LinkedHashMap<>(baselines));
                Reporter.log("BaselineStore: flushed " + baselines.size() + " locators to SQLite and JSON", LogLevel.DEBUG);
            } catch (Exception e) {
                Reporter.log("BaselineStore: Failed to flush: " + e.getMessage(), LogLevel.ERROR);
            }
            // Do NOT shut down SAVE_EXECUTOR here. Multi-suite JVM runs (Surefire fork-count=0)
            // call flush() between suites; shutting down the executor drops all post-flush saves
            // with a silent RejectedExecutionException. The JVM shutdown hook (static initializer)
            // owns the true terminal close.
            saveScheduled.set(false);
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            baselines.clear();
            dirtyKeys.clear();
            RECENT_CAPTURES.clear();
            loaded = isDiskDisabled();
        }
    }

    public static void clearStorage() {
        synchronized (LOCK) {
            clear();
            SQLITE.deleteAll();
        }
    }

    // ──────────────────────── Helpers ────────────────────────

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    /**
     * Escapes a value for use inside a CSS attribute selector (e.g. {@code [attr='value']}).
     * Handles {@code '}, {@code "}, {@code \}, {@code ]}, and control characters — preventing
     * selector structure alteration when attribute values come from live (potentially
     * attacker-influenced) DOM content.
     */
    static String escapeAttr(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length() + 4);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\'' -> sb.append("\\'");
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case ']'  -> sb.append("\\]");
                default   -> { if (c >= 0x20) sb.append(c); } // strip control chars
            }
        }
        return sb.toString();
    }

}
  
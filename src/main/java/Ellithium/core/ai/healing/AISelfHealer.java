package Ellithium.core.ai.healing;

import Ellithium.core.ai.reporting.AIHealingReporter;
import Ellithium.Utilities.ai.LLMProvider;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.ai.security.PIIBoundary;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import io.appium.java_client.AppiumBy;
import io.appium.java_client.AppiumDriver;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class AISelfHealer {
    // compiled once (were String.matches / replaceAll / split calls that compile the regex on every call)
    private static final java.util.regex.Pattern PURE_INDEX_EXPR = java.util.regex.Pattern.compile("\\[?\\d{1,2}\\]?");


    private static final ThreadLocal<LLMProvider> llmProviderThread = new ThreadLocal<>();
    private static final ThreadLocal<HealingStrategy> strategyThread = new ThreadLocal<>();

    private static volatile LLMProvider globalProvider;
    private static volatile HealingStrategy globalStrategy = HealingStrategy.DISABLED;
    private static volatile double confidenceThreshold = 0.85;

    static final long HEALED_CACHE_TTL_MS = 30 * 60 * 1_000L;
    /** Field label of a repeating-set selector cached by {@link #overrideHealedLocator}. */
    private static final String SET_FIELD_LABEL = "healed-set";
    private static final int  HEALED_CACHE_MAX     = 2_000;

    static class CachedLocator {
        final By newLocator;
        final String originalField;
        final double score;
        final long cachedAt;
        /** Frame indexes (from the top document) of the document the healed element lives in; null = not an iframe heal. */
        final java.util.List<Long> framePath;
        /**
         * Identity of that frame when the heal was cached (top frame count, window name, origin + path): an index alone names a different
         * document once a frame is inserted above it, so a replay checks this first. Null = unknown (never replayed).
         */
        final String frameIdentity;
        CachedLocator(By newLocator, String originalField, double score) {
            this(newLocator, originalField, score, null, null);
        }
        CachedLocator(By newLocator, String originalField, double score, java.util.List<Long> framePath, String frameIdentity) {
            this.newLocator = newLocator;
            this.originalField = originalField;
            this.score = score;
            this.cachedAt = System.currentTimeMillis();
            this.framePath = framePath == null ? null : java.util.List.copyOf(framePath);
            this.frameIdentity = frameIdentity;
        }
        boolean isExpired() {
            return System.currentTimeMillis() - cachedAt > HEALED_CACHE_TTL_MS;
        }
    }
    private static final ConcurrentHashMap<String, CachedLocator> globalHealedCache = new ConcurrentHashMap<>();

    private static final ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<By>> inFlight =
            new ConcurrentHashMap<>();

    // Circuit breaker for the LLM tier: after this many heals in a row whose LLM chain got no usable response (provider
    // down, quota exhausted, bad key), the rest of the run skips the LLM instead of paying the full wait per broken locator.
    // Reset by a usable response and by resetForSuite().
    private static final int LLM_CIRCUIT_LIMIT = 3;
    private static final java.util.concurrent.atomic.AtomicInteger llmConsecutiveFailures = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicBoolean llmCircuitLogged = new java.util.concurrent.atomic.AtomicBoolean();

    // Negative-result cache: locators confirmed unhealable within the TTL window.
    // Prevents repeated full LLM invocations (latency + token cost) for permanently-broken
    // locators in looping or parallel suites.
    private static final long UNHEALABLE_TTL_MS = 5 * 60 * 1_000L;
    private static final ConcurrentHashMap<String, Long> knownUnhealable = new ConcurrentHashMap<>();


    private static String cacheKey(WebDriver driver, By brokenLocator) {
        return pageContext(driver) + "##" + brokenLocator.toString();
    }

    static String pageContext(WebDriver driver) {
        try {
            if (driver instanceof AppiumDriver) {
                Object pkg = ((AppiumDriver) driver).getCapabilities().getCapability("appPackage");
                return pkg != null ? pkg.toString() : "mobile";
            }
            // within one heal the page does not change: read the URL once per (heal, driver) instead of once per caller
            Ellithium.core.ai.context.HealingContext heal = Ellithium.core.ai.context.HealingContext.currentOptional().orElse(null);
            if (heal == null) return pageContextOfUrl(driver.getCurrentUrl());
            java.util.Map<Integer, String> perDriver =
                    PAGE_CONTEXT_BY_HEAL.computeIfAbsent(heal, k -> new java.util.concurrent.ConcurrentHashMap<>());
            Integer driverKey = System.identityHashCode(driver);
            String known = perDriver.get(driverKey);
            if (known != null) return known;
            String ctx = pageContextOfUrl(driver.getCurrentUrl());
            perDriver.put(driverKey, ctx);
            return ctx;
        } catch (Exception e) {
            return "";
        }
    }

    /** Page context per heal (weakly keyed by the heal's context, so it disappears with the heal) and per driver. */
    private static final java.util.Map<Ellithium.core.ai.context.HealingContext, java.util.Map<Integer, String>> PAGE_CONTEXT_BY_HEAL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Web page context of an already-read URL (same normalisation as {@link #pageContext(WebDriver)}): query string removed, hash route
     * kept, and a fragment that carries secrets (OAuth {@code #access_token=...}) dropped, so no token ever becomes part of a cache key,
     * a stored baseline key or a source-patch proposal.
     */
    static String pageContextOfUrl(String url) {
        // secret parameters are redacted first (also ;name=value path parameters, which the query cut does not reach): the key never
        // carries a secret, and a baseline captured with an already-redacted page URL derives the same key as the live URL
        // (redactUrl is idempotent)
        return Ellithium.core.ai.security.PIIBoundary.stripSecretFragment(
                pageContextKeepingFragment(Ellithium.core.ai.security.PIIBoundary.redactUrl(url)));
    }

    private static String pageContextKeepingFragment(String url) {
        try {
            if (url == null) return "";
            // Locate '#' from position 0 so hash-before-'?' URLs (e.g. http://app/#/page?x=1)
            // are handled correctly. Strip the query string but keep the hash fragment so that
            // two different SPA routes sharing the same locator produce different cache keys.
            int hash = url.indexOf('#');
            int q    = url.indexOf('?');
            if (q < 0 && hash < 0) return url;          // plain URL — no fragments
            if (hash >= 0 && (q < 0 || hash < q)) {
                // Hash precedes '?' (typical SPA hash-routing): strip any trailing query
                // inside the hash segment (e.g. #/page?session=123 → #/page).
                int qInHash = url.indexOf('?', hash);
                return qInHash >= 0 ? url.substring(0, qInHash) : url;
            }
            // '?' precedes '#' (or no '#'): strip the query string, keep the hash.
            return hash >= 0 ? url.substring(0, q) + url.substring(hash) : url.substring(0, q);
        } catch (Exception e) {
            return "";
        }
    }

    public static By getCachedHealedLocator(WebDriver driver, By brokenLocator) {
        if (globalHealedCache.isEmpty()) return null;   // nothing cached: skip the page-URL round trip
        String key = cacheKey(driver, brokenLocator);
        CachedLocator cached = globalHealedCache.get(key);
        if (cached == null) return null;
        if (cached.isExpired()) { globalHealedCache.remove(key); return null; }
        // an iframe heal is never handed to a lookup in the caller's frame: there the same locator can match a different element of the
        // caller's own document (and a miss costs the fallback wait); it is replayed only by the frame-aware path (framedCacheEntry)
        return cached.framePath == null ? cached.newLocator : null;
    }

    /** The live cached heal of this locator on this page whose element lives in another frame, or null. */
    static CachedLocator framedCacheEntry(WebDriver driver, By brokenLocator) {
        if (globalHealedCache.isEmpty()) return null;
        CachedLocator cached = globalHealedCache.get(cacheKey(driver, brokenLocator));
        return cached != null && !cached.isExpired() && cached.framePath != null ? cached : null;
    }

    public static void cacheHealedLocator(WebDriver driver, By brokenLocator,
                                           By healedLocator, double score, String fieldLabel) {
        cacheHealedLocator(driver, brokenLocator, healedLocator, score, fieldLabel, null, null);
    }

    /** As above, recording the frame path and identity of the healed element's document (null path = not an iframe heal). */
    static void cacheHealedLocator(WebDriver driver, By brokenLocator, By healedLocator, double score, String fieldLabel,
                                   java.util.List<Long> framePath, String frameIdentity) {
        if (healedLocator == null) return;
        if (score < AIConfigLoader.getConfidenceThreshold()) return;
        String key = cacheKey(driver, brokenLocator);
        if (!replayable(key, brokenLocator)) return;
        if (globalHealedCache.size() >= HEALED_CACHE_MAX) trimHealedCache();
        // a newly validated heal replaces an earlier single-element entry (one that no longer resolves would otherwise
        // stay until its TTL and cost every later lookup a bounded wait plus a fresh heal); a live repeating-set
        // selector stored by overrideHealedLocator is kept, so multi-element lookups keep returning the whole set
        CachedLocator fresh = new CachedLocator(healedLocator, fieldLabel != null ? fieldLabel : "healed", score, framePath, frameIdentity);
        globalHealedCache.compute(key, (k, existing) ->
                (existing != null && !existing.isExpired() && SET_FIELD_LABEL.equals(existing.originalField)) ? existing : fresh);
    }

    /**
     * A heal may be replayed later without healing again only when it was decided against a recorded baseline of the broken locator on
     * this page (a warm heal, which passed the baseline-aware gates) and the click-effect check never flagged it. A cold-start heal is a
     * guess from the locator text alone: replaying it would apply one guess to every later lookup of the same locator on the page (a
     * dynamic grid reuses one selector for different rows), so it is healed afresh each time instead. Called before the heal records
     * its own baseline, so the check sees the state the heal was decided in. The cache key has the baseline store's page-key format,
     * so the page URL is not read a second time.
     */
    private static boolean replayable(String cacheKey, By brokenLocator) {
        if (Ellithium.core.ai.HealingTelemetryStore.hasEffectMismatch(brokenLocator.toString())) return false;
        try {
            return BaselineStore.getBaseline(cacheKey) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Force-caches a (possibly non-unique, repeating) healed locator, OVERWRITING any existing
     * entry. Used by multi-element set-healing: the orchestrator first caches the single anchor's
     * unique locator, then the set-heal replaces it with the repeating selector that matches the
     * whole renamed set, so later multi-element finds reuse the set — not one element.
     */
    public static void overrideHealedLocator(WebDriver driver, By brokenLocator,
                                             By healedLocator, double score, String fieldLabel) {
        if (healedLocator == null) return;
        if (score < AIConfigLoader.getConfidenceThreshold()) return;
        String key = cacheKey(driver, brokenLocator);
        if (!replayable(key, brokenLocator)) return;
        if (globalHealedCache.size() >= HEALED_CACHE_MAX) trimHealedCache();
        globalHealedCache.put(key,
                new CachedLocator(healedLocator, fieldLabel != null ? fieldLabel : SET_FIELD_LABEL, score));
    }

    /**
     * Keeps the healed-locator cache within {@link #HEALED_CACHE_MAX}: expired entries first, then the oldest. An evicted
     * entry only means a later lookup heals again; nothing is lost that a heal cannot rebuild.
     */
    private static void trimHealedCache() {
        globalHealedCache.entrySet().removeIf(e -> e.getValue().isExpired());
        int excess = globalHealedCache.size() - (HEALED_CACHE_MAX - 1);
        if (excess <= 0) return;
        globalHealedCache.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue().cachedAt))
                .limit(excess)
                .map(java.util.Map.Entry::getKey)
                .toList()
                .forEach(globalHealedCache::remove);
    }

    private static final int UNHEALABLE_MAX = 2_000;

    /** Bounds the negative cache: expired entries first, then the oldest (an evicted entry only allows a retry). */
    private static void trimUnhealable() {
        long now = System.currentTimeMillis();
        knownUnhealable.entrySet().removeIf(e -> now - e.getValue() >= UNHEALABLE_TTL_MS);
        int excess = knownUnhealable.size() - (UNHEALABLE_MAX - 1);
        if (excess <= 0) return;
        knownUnhealable.entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByValue())
                .limit(excess)
                .map(java.util.Map.Entry::getKey)
                .toList()
                .forEach(knownUnhealable::remove);
    }

    public static void resetForSuite() {
        globalHealedCache.clear();
        inFlight.clear();
        llmConsecutiveFailures.set(0);
        llmCircuitLogged.set(false);
        pendingPatches.clear();
        sourcePatchQueue.clearProposals();
        knownUnhealable.clear();
        // Clear per-locator mutation and strategy caches so a second suite (or a different
        // AUT loaded in the same JVM) does not receive stale strategy lists built for the
        // previous app's locator patterns.
        Ellithium.core.ai.scoring.LocatorMutationEngine.resetCache();
        Ellithium.core.ai.healing.SemanticLocatorResolver.resetCache();
        // Clear the per-file git-check registry so each file gets re-validated at
        // the start of a new suite run (not carried over from the previous one).
        Ellithium.core.ai.JavaSourceModifier.resetSessionState();
    }

    private static final ConcurrentLinkedQueue<SourcePatch> pendingPatches = new ConcurrentLinkedQueue<>();
    private static final SourcePatchQueue sourcePatchQueue = new SourcePatchQueue(pendingPatches);

    /** Represents a deferred source code patch with heal provenance for gating + conflict resolution. */
    public static class SourcePatch {
        public final String filePath;
        public final String fieldName;
        public final String byMethod;
        public final String byValue;
        public final String newLocatorExpression;
        public final double confidence;
        public final int    tier;
        /** The broken locator this patch replaces ({@code By.toString()}); null when unknown. */
        public final String brokenLocator;
        /** The page (context) the heal was made on; null when unknown. */
        public volatile String page;

        public SourcePatch(String filePath, String fieldName, String byMethod, String byValue,
                           String newLocatorExpression, double confidence, int tier) {
            this(filePath, fieldName, byMethod, byValue, newLocatorExpression, confidence, tier, null);
        }

        public SourcePatch(String filePath, String fieldName, String byMethod, String byValue,
                           String newLocatorExpression, double confidence, int tier, String brokenLocator) {
            this.filePath = filePath;
            this.fieldName = fieldName;
            this.byMethod = byMethod;
            this.byValue = byValue;
            this.newLocatorExpression = newLocatorExpression;
            this.confidence = confidence;
            this.tier = tier;
            this.brokenLocator = brokenLocator;
        }
    }

    private static final ThreadLocal<Double> LAST_HEAL_CONFIDENCE = new ThreadLocal<>();   // no entry until a heal sets one

    /** Confidence (0.0–1.0) of the most recent accepted Tier 4 heal on this thread. */
    public static double getLastHealConfidence() { Double v = LAST_HEAL_CONFIDENCE.get(); return v == null ? 0.0 : v; }

    // ──────────────────────── Public Source Patching API ────────────────────────

    static void queueSourcePatch(By brokenLocator, By healedBy,
                                 StackTraceElement[] stackTrace, double confidence, int tier) {
        try {
            HealingStrategy strategy = getEffectiveStrategy();
            if (strategy != HealingStrategy.HEAL_AND_NOTIFY) return;
            if (confidence < AIConfigLoader.getHealingStoreThreshold()) return;

            HealingContextBuilder.SourceLocation srcLoc = HealingContextBuilder.resolveSourceLocation(stackTrace);
            if (srcLoc == null || srcLoc.filePath == null) return;

            HealingContextBuilder.HealingContext tempCtx = new HealingContextBuilder.HealingContext();
            HealingContextBuilder.parseByLocator(brokenLocator.toString(), tempCtx);
            if (tempCtx.byMethod == null) return;

            String javaExpression = byToJavaExpression(healedBy);
            if (javaExpression == null) return;

            sourcePatchQueue.queue(new SourcePatch(
                    srcLoc.filePath, srcLoc.fieldName,
                    tempCtx.byMethod, tempCtx.byValue, javaExpression, confidence, tier, brokenLocator.toString()));

            Reporter.log("Source patch queued: By." + tempCtx.byMethod + "(\"" + tempCtx.byValue + "\") → "
                    + javaExpression + " in " + srcLoc.filePath
                    + " (tier " + tier + ", conf " + String.format("%.2f", confidence) + ")", LogLevel.DEBUG);
        } catch (Exception e) {
            // Source patching must never crash the test
        }
    }

    static void queueSourcePatch(By brokenLocator, By healedBy,
                                 HealingContextBuilder.SourceLocation srcLoc,
                                 double confidence, int tier) {
        queueSourcePatch(brokenLocator, healedBy, srcLoc, confidence, tier, null);
    }

    static void queueSourcePatch(By brokenLocator, By healedBy,
                                 HealingContextBuilder.SourceLocation srcLoc,
                                 double confidence, int tier, String page) {
        try {
            if (getEffectiveStrategy() != HealingStrategy.HEAL_AND_NOTIFY) return;
            if (confidence < AIConfigLoader.getHealingStoreThreshold()) return;
            if (srcLoc == null || srcLoc.filePath == null) return;

            HealingContextBuilder.HealingContext tempCtx = new HealingContextBuilder.HealingContext();
            HealingContextBuilder.parseByLocator(brokenLocator.toString(), tempCtx);
            if (tempCtx.byMethod == null) return;

            String javaExpression = byToJavaExpression(healedBy);
            if (javaExpression == null) return;

            SourcePatch patch = new SourcePatch(
                    srcLoc.filePath, srcLoc.fieldName,
                    tempCtx.byMethod, tempCtx.byValue, javaExpression, confidence, tier, brokenLocator.toString());
            patch.page = page;
            sourcePatchQueue.queue(patch);
            Reporter.log("Source patch queued: By." + tempCtx.byMethod + "(\"" + tempCtx.byValue + "\") → "
                    + javaExpression + " in " + srcLoc.filePath
                    + " (tier " + tier + ", conf " + String.format("%.2f", confidence) + ")", LogLevel.DEBUG);
        } catch (Exception e) {
            // Source patching must never crash the test
        }
    }

    private static final java.util.regex.Pattern APPIUM_BY_EXPR = java.util.regex.Pattern.compile("AppiumBy\\.([a-zA-Z]+):\\s*(.*)");
    private static final java.util.regex.Pattern BY_EXPR = java.util.regex.Pattern.compile("^By\\.([a-zA-Z]+):\\s*(.*)");

    public static String byToJavaExpression(By locator) {
        String str = locator.toString();
        boolean appium = locator instanceof AppiumBy || str.startsWith("AppiumBy.");
        java.util.regex.Matcher m = (appium ? APPIUM_BY_EXPR : BY_EXPR).matcher(str);
        if (!m.find()) return null;
        String method = m.group(1);
        String value = escapeJava(m.group(2).trim());
        return (appium ? "AppiumBy." : "By.") + method + "(\"" + value + "\")";
    }

    private static String escapeJava(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    // ──────────────────────── Initialization ────────────────────────

    public static void initialize(LLMProvider provider, HealingStrategy strategy, double threshold) {
        globalProvider = provider;
        globalStrategy = strategy;
        confidenceThreshold = threshold;
    }

    public static void initialize(LLMProvider provider, HealingStrategy strategy) {
        initialize(provider, strategy, 0.85);
    }

    public static void initializeForThread(LLMProvider provider, HealingStrategy strategy) {
        llmProviderThread.set(provider);
        strategyThread.set(strategy);
    }

    private static HealingStrategy getEffectiveStrategy() {
        HealingStrategy ts = strategyThread.get();
        return ts != null ? ts : globalStrategy;
    }

    public static LLMProvider getEffectiveProvider() {
        LLMProvider tp = llmProviderThread.get();
        return tp != null ? tp : globalProvider;
    }

    // ──────────────────────── Main Entry Points ────────────────────────

    public static WebElement attemptHeal(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace) {
        return attemptHeal(driver, brokenLocator, stackTrace, null);
    }

    /**
     * As {@link #attemptHeal(WebDriver, By, StackTraceElement[])}, additionally passing the
     * cross-tier candidate shortlist ({@code hints}, may be null) so the LLM prompt can present
     * the finalists earlier tiers narrowed to but could not differentiate — a far easier and
     * cheaper task for the model than open-ended DOM search.
     */
    public static WebElement attemptHeal(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace,
                                         Ellithium.core.ai.models.HealingHints hints) {
        if (getEffectiveStrategy() == HealingStrategy.DISABLED || getEffectiveProvider() == null) {
            return null;
        }
        LAST_HEAL_CONFIDENCE.remove();

        Reporter.log("[TIER 3] triggered: " + brokenLocator, LogLevel.INFO_YELLOW);

        By newLocator = healLocator(driver, brokenLocator, stackTrace, hints);

        if (newLocator != null) {
            CachedLocator cached = globalHealedCache.get(cacheKey(driver, brokenLocator));
            if (cached != null) {
                Reporter.log("[TIER 3] cached heal: " + brokenLocator + " → " + cached.newLocator, LogLevel.INFO_YELLOW);
            }
            try {
                WebElement found = driver.findElement(newLocator);
                BaselineStore.capture(driver, brokenLocator, found, getLastHealConfidence(), 3);
                return found;
            } catch (Exception e) {
                Reporter.log("AI Self-Healing: Healed locator also failed: " + e.getMessage(), LogLevel.ERROR);
                globalHealedCache.remove(cacheKey(driver, brokenLocator));
            }
        }
        return null;
    }

    static By healLocator(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace) {
        return healLocator(driver, brokenLocator, stackTrace, null);
    }

    static By healLocator(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace,
                          Ellithium.core.ai.models.HealingHints hints) {
        HealingStrategy strategy = getEffectiveStrategy();
        LLMProvider provider = getEffectiveProvider();
        if (strategy == HealingStrategy.DISABLED || provider == null) return null;

        String cacheKey = cacheKey(driver, brokenLocator);
        CachedLocator cached = globalHealedCache.get(cacheKey);
        // an iframe heal is replayed only by the frame-aware path: here the caller looks the locator up in its own frame
        if (cached != null && cached.framePath == null) {
            if (!cached.isExpired()) {
                LAST_HEAL_CONFIDENCE.set(cached.score);
                return cached.newLocator;
            }
            globalHealedCache.remove(cacheKey);
        }

        Long failedAt = knownUnhealable.get(cacheKey);
        if (failedAt != null) {
            if (System.currentTimeMillis() - failedAt < UNHEALABLE_TTL_MS) {
                Reporter.log("[TIER 3] Skipping LLM — locator known unhealable (negative cache, TTL not expired)",
                        LogLevel.DEBUG);
                return null;
            }
            knownUnhealable.remove(cacheKey);
        }

        java.util.concurrent.CompletableFuture<By> mine = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<By> existing = inFlight.putIfAbsent(cacheKey, mine);
        if (existing != null) {
            try {
                // the owner may run the whole LLM chain (all retries), not one attempt: wait for that, within this heal's budget
                By shared = existing.get(Math.min(llmChainBudgetMs(), Math.max(0L,
                                Ellithium.core.ai.context.HealingContext.currentRemainingMillis())),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (shared != null) {
                    CachedLocator sharedCache = globalHealedCache.get(cacheKey);
                    if (sharedCache != null) LAST_HEAL_CONFIDENCE.set(sharedCache.score);
                }
                return shared;
            } catch (Exception e) {
                return null;
            }
        }
        try {
            By result = healLocatorInternal(driver, brokenLocator, stackTrace, strategy, provider, hints);
            if (result == null) {
                if (knownUnhealable.size() >= UNHEALABLE_MAX) trimUnhealable();
                knownUnhealable.put(cacheKey, System.currentTimeMillis());
            }
            mine.complete(result);
            return result;
        } catch (Throwable t) {
            mine.complete(null);
            if (t instanceof InterruptedException) Thread.currentThread().interrupt();
            Reporter.log("AI Self-Healing: Tier 3 heal aborted by unexpected error — falling through: "
                    + t.getMessage(), LogLevel.WARN);
            return null;
        } finally {
            inFlight.remove(cacheKey, mine);
        }
    }

    private static By healLocatorInternal(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace,
                                           HealingStrategy strategy, LLMProvider provider,
                                           Ellithium.core.ai.models.HealingHints hints) {
        LAST_HEAL_CONFIDENCE.remove();
        // the LLM only SELECTs one of the shortlisted candidates or ABSTAINs: every accepted answer is an element the
        // local tiers already harvested and scored, never a selector the model wrote
        final boolean shortlistOnly = true;
        final int shortlistSize = (hints == null) ? 0
                : (hints.getTier2TopCandidates().isEmpty() ? hints.shortlistSize() : hints.getTier2TopCandidates().size());
        if (shortlistSize == 0) {
            // decided before the context build: page source, DOM, accessibility tree and screenshot would be discarded
            Reporter.log("[TIER 3] no shortlist to choose from in shortlist-only mode -> abstaining without an LLM call", LogLevel.DEBUG);
            return null;
        }
        if (llmConsecutiveFailures.get() >= LLM_CIRCUIT_LIMIT) {
            if (llmCircuitLogged.compareAndSet(false, true)) {
                Reporter.log("[TIER 3] LLM skipped for the rest of this run: the last " + LLM_CIRCUIT_LIMIT
                        + " LLM heals got no usable response (provider unavailable, quota or key) — check the provider", LogLevel.WARN);
            }
            return null;
        }
        HealingContextBuilder.HealingContext ctx =
                HealingContextBuilder.build(driver, brokenLocator, stackTrace, provider, strategy, hints);

        String systemPrompt = HealingPromptBuilder.buildSystemPrompt(ctx.isMobile);
        String userPrompt = HealingPromptBuilder.buildUserPrompt(ctx);
        userPrompt = userPrompt + HealingPromptBuilder.buildShortlistSection(hints, ctx.baseline != null);

        int maxRetries = AIConfigLoader.isCI() ? 1 : AIConfigLoader.getLlmMaxRetries();
        String llmResponse;
        if (ctx.screenshot != null && provider.supportsVision()) {
            String combinedPrompt = systemPrompt + "\n\n" + userPrompt;
            llmResponse = queryLLMWithVisionRetry(provider, combinedPrompt, ctx.screenshot, maxRetries);
        } else {
            llmResponse = queryLLMWithRetry(provider, systemPrompt, userPrompt, maxRetries);
        }
        if (llmResponse == null || llmResponse.isBlank()) llmConsecutiveFailures.incrementAndGet();
        else llmConsecutiveFailures.set(0);
        HealingResponseParser.ParseOutcome parseOutcome = HealingResponseParser.parseTier3Outcome(llmResponse, shortlistSize, shortlistOnly);
        java.util.List<HealingResult> candidates = parseOutcome.candidates();
        if (llmResponse == null || llmResponse.isBlank()) {
            Reporter.log("AI Self-Healing: LLM returned no response after retries", LogLevel.ERROR);
        } else if (!parseOutcome.validStructure()) {
            Reporter.log("AI Self-Healing: Failed to parse structured candidates from LLM response", LogLevel.ERROR);
        } else if (parseOutcome.explicitAbstention()) {
            Reporter.log("AI Self-Healing: LLM explicitly abstained from recommending a replacement locator", LogLevel.DEBUG);
        }

        ElementFingerprint baseline = BaselineStore.getBaseline(driver, brokenLocator);
        By acceptedLocator = null;
        HealingResult acceptedResult = null;

        String category = Ellithium.core.ai.HealingTelemetryStore.categoryForAction(ctx.actionType);
        String lastRejectionReason = null;

        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
        for (HealingResult candidate : candidates) {
            if (!candidate.isConfidentEnough(confidenceThreshold)) {
                lastRejectionReason = "below-confidence-threshold";
                Reporter.log("[TIER 3] candidate skipped (conf=" + String.format("%.2f", candidate.getConfidence())
                        + "): " + candidate.getNewLocatorExpression(), LogLevel.DEBUG);
                continue;
            }

            if (strategy == HealingStrategy.SUGGEST_ONLY) {
                Reporter.log("[TIER 3] suggestion: " + candidate.getNewLocatorExpression()
                        + " (conf=" + String.format("%.2f", candidate.getConfidence()) + ")", LogLevel.INFO_BLUE);
                continue;
            }

            By candidateLocator = null;
            WebElement foundEl = null;
            java.util.Map<String, Object> candidateAttrs = null;
            boolean resolvedFromShortlist = false;
            boolean locatorReconstructed = false;
            ShortlistMatch idxMatch = null;
            String expr = candidate.getNewLocatorExpression();
            boolean pureIndexExpr = expr != null && PURE_INDEX_EXPR.matcher(expr.trim()).matches();
            if (expr != null && !expr.isBlank() && !pureIndexExpr) {
                candidateLocator = HealingResponseParser.parseByFromExpression(expr);
                if (candidateLocator instanceof By.ByTagName) {
                    lastRejectionReason = "bare-tagname-disallowed";
                    Reporter.log("[TIER 3] rejecting bare By.tagName candidate: " + expr, LogLevel.DEBUG);
                    candidateLocator = null;
                } else if (candidateLocator != null) {
                    idxMatch = (candidate.hasCandidateIndex() && hints != null)
                            ? resolveCandidateFromShortlist(driver, hints, candidate.getCandidateIndex())
                            : null;
                    MultiMatchResolution mm = resolveExplicitCandidateLocator(
                            driver, baseline, hints, candidateLocator, idxMatch);
                    if (mm != null) {
                        foundEl = mm.element();
                        resolvedFromShortlist = mm.fromShortlist();
                        if (mm.uniqueLocator() != null && !mm.uniqueLocator().equals(candidateLocator)) {
                            candidateLocator = mm.uniqueLocator();
                            locatorReconstructed = true;
                        }
                        candidateAttrs = mm.attrs();
                    } else {
                        lastRejectionReason = "not-found-in-dom";
                        Reporter.log("[TIER 3] candidate not found in DOM: " + expr, LogLevel.DEBUG);
                    }
                }
            }

            if (foundEl == null && candidate.hasCandidateIndex() && hints != null) {
                ShortlistMatch match = (idxMatch != null)
                        ? idxMatch
                        : resolveCandidateFromShortlist(driver, hints, candidate.getCandidateIndex());
                if (match != null) {
                    foundEl = match.element();
                    candidateLocator = match.locator();
                    candidateAttrs = match.attrs();
                    resolvedFromShortlist = true;
                }
            }

            if (candidateLocator == null || foundEl == null) continue;
            if (candidateLocator instanceof By.ByTagName) {
                lastRejectionReason = "bare-tagname-disallowed";
                Reporter.log("[TIER 3] rejecting bare By.tagName locator: " + candidateLocator, LogLevel.DEBUG);
                continue;
            }

            String rejReason = evaluateCandidateRejection(driver, baseline, foundEl, candidate, candidateAttrs,
                    shortlistOnly && resolvedFromShortlist);
            if (rejReason == null) {
                acceptedLocator = candidateLocator;
                boolean rewriteExpr = (resolvedFromShortlist || locatorReconstructed || expr == null || expr.isBlank() || pureIndexExpr);
                String normalizedExpr = rewriteExpr ? toJavaByExpression(candidateLocator) : expr;
                acceptedResult = normalizedExpr.equals(expr)
                        ? candidate
                        : new HealingResult(normalizedExpr, candidate.getConfidence(),
                                candidate.getReasoning(), candidate.getCandidateIndex());
                break;
            }
            lastRejectionReason = rejReason;
        }
        boolean transportOrParseFailure = (llmResponse == null || llmResponse.isBlank() || !parseOutcome.validStructure());
        if ((acceptedLocator == null || acceptedResult == null)
                && transportOrParseFailure
                && strategy != HealingStrategy.SUGGEST_ONLY
                && AIConfigLoader.isTier3FallbackToTier2Top1()) {
            ShortlistMatch fallback = tryTier2Top1RecoveryFallback(driver, hints, baseline);
            if (fallback != null && !(fallback.locator() instanceof By.ByTagName)) {
                acceptedLocator = fallback.locator();
                acceptedResult = new HealingResult(
                        toJavaByExpression(acceptedLocator),
                        Math.max(0.0, fallback.score()),
                        "Tier 3 Recovery Mode fallback to Tier 2 Top-1 candidate #" + fallback.rank(),
                        fallback.rank());
                Reporter.log(String.format(java.util.Locale.ROOT,
                        "[TIER 3 - Recovery Fallback] Accepted Tier 2 Top-1 candidate #%d (score=%.3f): %s",
                        fallback.rank(), fallback.score(), acceptedLocator), LogLevel.INFO_YELLOW);
            }
        }
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }

        if (acceptedLocator == null || acceptedResult == null) {
            if (strategy != HealingStrategy.SUGGEST_ONLY) {
                String telemetryReason = (llmResponse == null || llmResponse.isBlank()) ? "llm-empty-or-transport"
                        : !parseOutcome.validStructure() ? "llm-parse-error"
                        : parseOutcome.explicitAbstention() ? "llm-explicit-abstention"
                        : (lastRejectionReason != null ? lastRejectionReason : "no-valid-candidate");
                Ellithium.core.ai.HealingTelemetryStore.record(3, brokenLocator.toString(), null, 0.0, false,
                        null, category, telemetryReason);
            }
            if (strategy == HealingStrategy.SUGGEST_ONLY) return null;
            Reporter.log("AI Self-Healing: No candidate passed validation", LogLevel.ERROR);
            return null;
        }


        LAST_HEAL_CONFIDENCE.set(acceptedResult.getConfidence());

        Ellithium.core.ai.HealingTelemetryStore.record(3, brokenLocator.toString(),
                acceptedLocator.toString(), acceptedResult.getConfidence(), true, null, category);

        String fieldLabel = ctx.fieldName != null ? ctx.fieldName : ctx.methodName;
        cacheHealedLocator(driver, brokenLocator, acceptedLocator, acceptedResult.getConfidence(), fieldLabel);

        AIHealingReporter.queueChange(
                ctx.filePath != null ? ctx.filePath : "unknown",
                brokenLocator.toString(),
                acceptedResult,
                ctx.pageClassName,
                ctx.methodName,
                ctx.actionType,
                ctx.lineNumber);

        if (ctx.filePath != null
                && acceptedResult.getConfidence() >= AIConfigLoader.getHealingStoreThreshold()) {
            sourcePatchQueue.queue(new SourcePatch(
                    ctx.filePath, ctx.fieldName, ctx.byMethod, ctx.byValue,
                    acceptedResult.getNewLocatorExpression(), acceptedResult.getConfidence(), 3, brokenLocator.toString()));
            Reporter.log("Source patch queued: By." + ctx.byMethod + "(\"" + ctx.byValue + "\") → "
                    + acceptedResult.getNewLocatorExpression() + " in " + ctx.filePath
                    + " (tier 3, conf " + String.format("%.2f", acceptedResult.getConfidence()) + ")",
                    LogLevel.DEBUG);
        }

        Reporter.log("[TIER 3] healed: " + brokenLocator + " → "
                + acceptedResult.getNewLocatorExpression()
                + " (conf=" + String.format("%.2f", acceptedResult.getConfidence()) + ")", LogLevel.INFO_GREEN);

        return acceptedLocator;
    }

    private static java.util.Map<String, Object> extractCandidateAttrsForSafety(
            WebDriver driver, WebElement el, java.util.Map<String, Object> hintAttrs) {
        if (hintAttrs != null && !hintAttrs.isEmpty()) {
            return hintAttrs;
        }
        if (driver != null && el != null) {
            try {
                java.util.List<java.util.Map<String, Object>> batch =
                        Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, java.util.List.of(el));
                if (batch != null && !batch.isEmpty() && batch.get(0) != null) {
                    return batch.get(0);
                }
            } catch (Exception ignored) {}
        }
        if (el == null) return java.util.Collections.emptyMap();
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        safePutAttr(m, "tag", safeCall(el::getTagName));
        safePutAttr(m, "id", safeGetElAttr(el, "id"));
        safePutAttr(m, "name", safeGetElAttr(el, "name"));
        safePutAttr(m, "type", safeGetElAttr(el, "type"));
        safePutAttr(m, "role", safeGetElAttr(el, "role"));
        safePutAttr(m, "aria-label", safeGetElAttr(el, "aria-label"));
        safePutAttr(m, "placeholder", safeGetElAttr(el, "placeholder"));
        safePutAttr(m, "alt", safeGetElAttr(el, "alt"));
        safePutAttr(m, "text", safeCall(el::getText));
        return m;
    }

    private static String safeCall(java.util.concurrent.Callable<String> fn) {
        try { return fn.call(); } catch (Exception ignored) { return null; }
    }

    private static String safeGetElAttr(WebElement el, String attr) {
        try { return el.getAttribute(attr); } catch (Exception ignored) { return null; }
    }

    private static void safePutAttr(java.util.Map<String, Object> m, String key, String val) {
        if (val != null && !val.isBlank()) m.put(key, val);
    }

    /** Set by the orchestrator while a forced Top-1 cascade asks Tier 3 (enables the optional ABSTAIN -> bestCandidateIndex override). */
    private static String checkHardSemanticVetoes(ElementFingerprint baseline, java.util.Map<String, Object> candAttrs) {
        return checkHardSemanticVetoes(baseline, candAttrs, false);
    }

    /** {@code skipOpposingLandmark}: a Tier-3 SELECT is not blocked by the local landmark heuristic; every other veto still applies. */
    static String checkHardSemanticVetoes(ElementFingerprint baseline, java.util.Map<String, Object> candAttrs, boolean skipOpposingLandmark) {
        if (baseline == null || candAttrs == null || candAttrs.isEmpty()) return null;
        if (ElementFingerprint.hasNumericIdentifierContradiction(baseline, candAttrs)
                && !ElementFingerprint.isDynamicCountWithStrongIdAndHrefMatch(baseline, candAttrs)) {
            return "hard-veto-numeric-contradiction";
        }
        Object cLmObj = candAttrs.get("landmark");
        String cLm = cLmObj != null ? cLmObj.toString() : null;
        if (!skipOpposingLandmark && ElementFingerprint.isOpposingSemanticLandmark(baseline.effectiveLandmark(), cLm)) {
            return "hard-veto-opposing-landmark";
        }
        if (ElementFingerprint.hasOpposingFormId(baseline, candAttrs)) {
            return "hard-veto-opposing-form";
        }
        Object cIdObj = candAttrs.get("id");
        String cId = cIdObj != null ? cIdObj.toString() : null;
        if (ElementFingerprint.hasSiblingVariantSuffixConflict(baseline.getId(), cId)) {
            return "hard-veto-sibling-variant-id";
        }
        Object cTxtObj = candAttrs.get("text");
        String cTxt = cTxtObj != null ? cTxtObj.toString() : null;
        if (ElementFingerprint.hasOpposingActionPair(baseline.getText(), cTxt)) {
            return "hard-veto-opposing-action";
        }
        if (ElementFingerprint.isRecycledAutoIdContradiction(baseline, candAttrs)) {
            return "hard-veto-recycled-autoid";
        }
        if (ElementFingerprint.hasIncompatibleInputTypeContradiction(baseline, candAttrs)) {
            return "hard-veto-incompatible-input-type";
        }
        if (ElementFingerprint.hasGridAnchorContradiction(baseline, candAttrs)) {
            return "hard-veto-grid-anchor-contradiction";
        }
        return null;
    }

    private static String checkAmbiguousSiblingItemContradiction(
            WebDriver driver,
            ElementFingerprint baseline,
            WebElement foundEl,
            java.util.Map<String, Object> candAttrs) {
        if (baseline == null || foundEl == null || candAttrs == null
                || !(driver instanceof org.openqa.selenium.JavascriptExecutor js)) {
            return null;
        }
        if (!ElementFingerprint.hasZeroTextSimilarityOnLabeledPair(baseline, candAttrs)) {
            return null;
        }
        if (ElementFingerprint.hasCorroboratingUniqueAttribute(baseline, candAttrs)) {
            return null;
        }
        try {
            Object raw = js.executeScript(
                    "var el = arguments[0];"
                    + "if (!el || !el.parentElement) return null;"
                    + "var p = el.parentElement;"
                    + "var tag = (el.tagName || '').toLowerCase();"
                    + "var cls = (el.className && typeof el.className === 'string') ? el.className.trim().replace(/\\s+/g, ' ') : '';"
                    + "var clsSet = {};"
                    + "if (cls) { cls.split(' ').forEach(function(t){ if (t.length >= 4 && !/^(active|selected|focus|focused|hover)$/.test(t)) clsSet[t] = true; }); }"
                    + "var sibs = [];"
                    + "var ch = p.children;"
                    + "for (var i = 0; i < ch.length && sibs.length < 30; i++) {"
                    + "  var c = ch[i]; if (c === el) continue;"
                    + "  if ((c.tagName || '').toLowerCase() !== tag) continue;"
                    + "  var cCls = (c.className && typeof c.className === 'string') ? c.className.trim().replace(/\\s+/g, ' ') : '';"
                    + "  if (cls) {"
                    + "    var same = (cCls === cls);"
                    + "    if (!same && cCls) { var parts = cCls.split(' '); for (var k = 0; k < parts.length; k++) { if (clsSet[parts[k]]) { same = true; break; } } }"
                    + "    if (!same) continue;"
                    + "  }"
                    + "  var txt = (c.innerText || c.textContent || '').trim().replace(/\\s+/g, ' ');"
                    + "  if (txt) sibs.push(txt);"
                    + "}"
                    + "return { tag: tag, cls: cls, elRole: el.getAttribute('role') || '',"
                    + "  pId: p.id || '', pCls: (typeof p.className === 'string' ? p.className : ''),"
                    + "  pRole: p.getAttribute('role') || '', sibs: sibs };",
                    foundEl);
            if (!(raw instanceof java.util.Map<?, ?> info)) {
                return null;
            }
            Object sibsObj = info.get("sibs");
            if (!(sibsObj instanceof java.util.List<?> rawSibs) || rawSibs.size() < 2) {
                return null;
            }
            java.util.List<String> sibTexts = new java.util.ArrayList<>(rawSibs.size());
            for (Object s : rawSibs) {
                if (s != null) {
                    String st = s.toString().trim();
                    if (!st.isEmpty()) sibTexts.add(st);
                }
            }
            if (sibTexts.size() < 2) {
                return null;
            }
            String tag = info.get("tag") != null ? info.get("tag").toString() : "";
            String cls = info.get("cls") != null ? info.get("cls").toString() : "";
            String elRole = info.get("elRole") != null ? info.get("elRole").toString() : "";
            String pId = info.get("pId") != null ? info.get("pId").toString() : "";
            String pCls = info.get("pCls") != null ? info.get("pCls").toString() : "";
            String pRole = info.get("pRole") != null ? info.get("pRole").toString() : "";
            if (ElementFingerprint.hasCollectionContainerMarker(tag, cls, elRole, pId, pCls, pRole)) {
                return "hard-veto-ambiguous-sibling-item";
            }
            Object candTextObj = candAttrs.get("text");
            String candText = candTextObj != null ? candTextObj.toString() : null;
            if (!"a".equalsIgnoreCase(tag)
                    && !"navigation".equalsIgnoreCase(baseline.getLandmark())
                    && ElementFingerprint.isRepeatedTemplateSeriesContradiction(baseline.getText(), candText, sibTexts)) {
                return "hard-veto-ambiguous-sibling-item";
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static String evaluateCandidateRejection(
            WebDriver driver,
            ElementFingerprint baseline,
            WebElement foundEl,
            HealingResult candidate,
            java.util.Map<String, Object> hintAttrs,
            boolean tier3ShortlistSelect) {
        if (baseline == null) return null;

        java.util.Map<String, Object> candAttrs = extractCandidateAttrsForSafety(driver, foundEl, hintAttrs);
        boolean skipLandmark = tier3ShortlistSelect;   // a shortlist SELECT is not blocked by the landmark heuristic alone
        String veto = checkHardSemanticVetoes(baseline, candAttrs, skipLandmark);
        if (veto == null && skipLandmark && checkHardSemanticVetoes(baseline, candAttrs, false) != null) {
            Reporter.log("[TIER 3] shortlist SELECT kept despite the local opposing-landmark heuristic", LogLevel.DEBUG);
        }
        if (veto == null) {
            veto = checkAmbiguousSiblingItemContradiction(driver, baseline, foundEl, candAttrs);
        }
        if (veto != null) {
            Reporter.log("[TIER 3] candidate rejected (" + veto + "): "
                    + candidate.getNewLocatorExpression(), LogLevel.DEBUG);
            return veto;
        }

        double matchScore = baseline.scoreSimilarity(foundEl);
        double llmConf = candidate.getConfidence();
        // Bypass attribute match floor when LLM is strongly confident (>= 0.80) AND all semantic vetoes passed
        if (llmConf < 0.80 && matchScore > 0.0 && matchScore < AIConfigLoader.getTier3BaselineMatchFloor()) {
            Reporter.log("[TIER 3] candidate rejected (baseline mismatch score=" + String.format("%.2f", matchScore)
                    + "): " + candidate.getNewLocatorExpression(), LogLevel.DEBUG);
            return "baseline-match-below-floor";
        }

        String baselineTag = baseline.getTagName();
        if (baselineTag != null && !baselineTag.isBlank()) {
            try {
                String candidateTag = foundEl.getTagName();
                if (candidateTag != null && !candidateTag.equalsIgnoreCase(baselineTag)) {
                    double highConfFloor = Math.max(0.80, AIConfigLoader.getConfidenceThreshold());
                    boolean compatibleSwap = isTagTransitionCompatible(baseline, baselineTag, candidateTag, candAttrs, foundEl)
                            && candidate.isConfidentEnough(highConfFloor);
                    if (!compatibleSwap) {
                        Reporter.log("[TIER 3] candidate rejected (tag mismatch <" + baselineTag
                                + "> ≠ <" + candidateTag + ">): "
                                + candidate.getNewLocatorExpression(), LogLevel.DEBUG);
                        return "tag-mismatch";
                    }
                    Reporter.log("[TIER 3] accepted compatible tag transition <" + baselineTag
                            + "> -> <" + candidateTag + "> at conf="
                            + String.format(java.util.Locale.ROOT, "%.2f", candidate.getConfidence()),
                            LogLevel.DEBUG);
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    // ──────────────────────── LLM Retry Logic ────────────────────────

    private static String queryLLMWithRetry(LLMProvider provider, String systemPrompt, String userPrompt, int maxRetries) {
        return runLlmChain("LLM", cancelled -> attemptWithRetries(provider, systemPrompt, userPrompt, maxRetries, false, null, cancelled), maxRetries);
    }

    /** Longest an LLM chain (every attempt of one heal) may run. */
    private static long llmChainBudgetMs() {
        int retries = AIConfigLoader.isCI() ? 1 : AIConfigLoader.getLlmMaxRetries();
        return (long) AIConfigLoader.getLlmHealMaxWaitMs() * retries + 5_000L;
    }

    /**
     * Runs one LLM chain on the Tier-3 pool within ONE budget: the configured per-attempt wait times the attempts, capped
     * by what is left of this heal's deadline (was: the full chain even when the heal's own budget had run out). On
     * timeout or interrupt the chain is told to stop, so no further attempt starts after this heal has returned. The
     * heal's context travels with the chain, so the provider sees the same deadline.
     */
    private static String runLlmChain(String label, java.util.function.Function<java.util.concurrent.atomic.AtomicBoolean, String> chain,
                                      int maxRetries) {
        long configured = (long) AIConfigLoader.getLlmHealMaxWaitMs() * maxRetries + 5_000L;
        long totalMs = Math.min(configured, Math.max(0L, Ellithium.core.ai.context.HealingContext.currentRemainingMillis()));
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        Ellithium.core.ai.context.HealingContext heal = Ellithium.core.ai.context.HealingContext.current();
        java.util.concurrent.CompletableFuture<String> future =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    if (heal == null) return chain.apply(cancelled);
                    try {
                        return Ellithium.core.ai.context.HealingContext.callWith(heal, () -> chain.apply(cancelled));
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new java.util.concurrent.CompletionException(e);
                    }
                }, HealingContextBuilder.tier3PrepPool());
        try {
            return future.get(totalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            Reporter.log("AI Self-Healing: " + label + " retry chain timed out after " + totalMs + "ms.", LogLevel.ERROR);
            return null;
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            Reporter.log("AI Self-Healing: " + label + " retry chain failed: " + cause.getMessage(), LogLevel.ERROR);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            cancelled.set(true);
            future.cancel(true);
        }
    }

    private static long backoffMs(int attempt) {
        return 300L * (1L << (attempt - 1))
                + java.util.concurrent.ThreadLocalRandom.current().nextLong(100);
    }

    private static String attemptWithRetries(LLMProvider provider, String systemPrompt, String userPrompt,
                                             int maxRetries, boolean vision, byte[] screenshot,
                                             java.util.concurrent.atomic.AtomicBoolean cancelled) {
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) return null;   // the heal already returned
            try {
                String response = vision
                        ? provider.askWithVision(systemPrompt + "\n\n" + userPrompt, screenshot)
                        : provider.askStructured(systemPrompt, userPrompt);
                if (response != null && !response.isBlank()) return response;
                // no usable response (providers report HTTP errors as null): back off like a failed attempt
                // (was: retried at once, hammering a provider that is rate-limiting or down)
                if (attempt < maxRetries && !sleepBackoff(attempt, cancelled)) return null;
            } catch (UnsupportedOperationException e) {
                if (vision) {
                    Reporter.log("AI Self-Healing: Vision not supported at runtime, falling back to text-only", LogLevel.WARN);
                    return attemptWithRetries(provider, systemPrompt, userPrompt, maxRetries, false, null, cancelled);
                }
            } catch (Exception e) {
                if (attempt == maxRetries) {
                    Reporter.log("AI Self-Healing: LLM failed after " + maxRetries + " attempts: " + e.getMessage(), LogLevel.ERROR);
                    return null;
                }
                Reporter.log("AI Self-Healing: LLM attempt " + attempt + " failed (" + e.getMessage() + "), retrying...", LogLevel.WARN);
                if (!sleepBackoff(attempt, cancelled)) return null;
            }
        }
        return null;
    }

    /** Sleeps the retry backoff; false when the chain was cancelled or interrupted meanwhile (interrupt status kept). */
    private static boolean sleepBackoff(int attempt, java.util.concurrent.atomic.AtomicBoolean cancelled) {
        try {
            Thread.sleep(backoffMs(attempt));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !cancelled.get();
    }

    private static String queryLLMWithVisionRetry(LLMProvider provider, String prompt, byte[] screenshot, int maxRetries) {
        return runLlmChain("Vision LLM", cancelled -> attemptWithRetries(provider, "", prompt, maxRetries, true, screenshot, cancelled), maxRetries);
    }

    // ──────────────────────── Deferred Patch Application ────────────────────────

    public static Map<String, SourcePatch> resolvePatchConflicts(Iterable<SourcePatch> patches) {
        return sourcePatchQueue.resolvePatchConflicts(patches);
    }

    public static void applyDeferredPatches() {
        sourcePatchQueue.apply();
    }

    private static final java.util.Set<String> CLICKABLE_TAG_COMPAT = java.util.Set.of(
            "a", "button", "span", "svg", "path", "i", "div", "li", "label",
            "img", "h1", "h2", "h3", "h4", "h5", "h6", "p", "strong", "em"
    );

    private static final java.util.Set<String> SELECT_TAG_COMPAT = java.util.Set.of(
            "select", "div", "input", "button", "label", "span"
    );

    private static final java.util.Set<String> TEXT_INPUT_TAG_COMPAT = java.util.Set.of(
            "input", "textarea", "div", "span"
    );

    private static final java.util.Set<String> INPUT_TAG_COMPAT = java.util.Set.of(
            "input", "textarea", "button", "div", "span", "label"
    );

    private static final java.util.Set<String> CLICKABLE_INPUT_TYPES = java.util.Set.of(
            "submit", "button", "reset", "image"
    );

    static boolean isTagTransitionCompatible(ElementFingerprint baseline, String baselineTag,
                                             String candidateTag, java.util.Map<String, Object> candAttrs,
                                             WebElement foundEl) {
        if (baselineTag == null || candidateTag == null) return false;
        String b = baselineTag.trim().toLowerCase(java.util.Locale.ROOT);
        String c = candidateTag.trim().toLowerCase(java.util.Locale.ROOT);
        if (b.equals(c)) return true;

        if ("input".equals(b) || "input".equals(c)) {
            String bType = (baseline != null && baseline.getType() != null)
                    ? baseline.getType().trim().toLowerCase(java.util.Locale.ROOT) : "";
            String cType = "";
            if (candAttrs != null && candAttrs.get("type") != null) {
                cType = candAttrs.get("type").toString().trim().toLowerCase(java.util.Locale.ROOT);
            } else if (foundEl != null) {
                String raw = safeGetElAttr(foundEl, "type");
                if (raw != null) cType = raw.trim().toLowerCase(java.util.Locale.ROOT);
            }

            if ("a".equals(b) || "a".equals(c)) {
                // Strict guard: ONLY clickable <input type="submit|button|reset|image"> <-> <a>
                if ("input".equals(c)) {
                    return CLICKABLE_INPUT_TYPES.contains(cType);
                }
                if (!bType.isEmpty()) {
                    return CLICKABLE_INPUT_TYPES.contains(bType);
                }
                return baseline != null && hasClickableInputCues(baseline);
            }
        }
        return areTagsSemanticallyCompatible(baselineTag, candidateTag);
    }

    private static boolean hasClickableInputCues(ElementFingerprint b) {
        if (b == null) return false;
        if (b.getPlaceholder() != null && !b.getPlaceholder().isBlank()) return false;
        String role = b.getRole() != null ? b.getRole().trim().toLowerCase(java.util.Locale.ROOT) : "";
        if ("button".equals(role) || "link".equals(role)) return true;
        if ("textbox".equals(role) || "searchbox".equals(role) || "combobox".equals(role)) return false;
        String hintText = ((b.getId() != null ? b.getId() : "") + " "
                + (b.getClassName() != null ? b.getClassName() : "")).toLowerCase(java.util.Locale.ROOT);
        return (hintText.contains("button") || hintText.contains("btn") || hintText.contains("submit")
                || hintText.contains("cta"))
                && b.getText() != null && !b.getText().isBlank();
    }

    /**
     * Checks whether two element tag names belong to the same interactive semantic family
     * (e.g. {@code a <-> button <-> span/svg/div}, {@code select <-> div/input}) so legitimate
     * DOM markup refactors are accepted when LLM confidence is high.
     */
    static boolean areTagsSemanticallyCompatible(String baselineTag, String candidateTag) {
        if (baselineTag == null || candidateTag == null) return false;
        String b = baselineTag.trim().toLowerCase(java.util.Locale.ROOT);
        String c = candidateTag.trim().toLowerCase(java.util.Locale.ROOT);
        if (b.isEmpty() || c.isEmpty()) return false;
        if (b.equals(c)) return true;
        if ("select".equals(b) || "select".equals(c)) {
            return SELECT_TAG_COMPAT.contains(b) && SELECT_TAG_COMPAT.contains(c);
        }
        if ("textarea".equals(b) || "textarea".equals(c)) {
            return TEXT_INPUT_TAG_COMPAT.contains(b) && TEXT_INPUT_TAG_COMPAT.contains(c);
        }
        if ("input".equals(b) || "input".equals(c)) {
            return INPUT_TAG_COMPAT.contains(b) && INPUT_TAG_COMPAT.contains(c);
        }
        return CLICKABLE_TAG_COMPAT.contains(b) && CLICKABLE_TAG_COMPAT.contains(c);
    }

    private record MultiMatchResolution(WebElement element, By uniqueLocator,
                                        java.util.Map<String, Object> attrs, boolean fromShortlist) {}

    /**
     * Resolves an LLM-emitted explicit locator cleanly: single match directly; multi-match filters to
     * visible elements first, honors a corroborating shortlist handle when present inside the matched pool,
     * otherwise ranks visible candidates by Tier-2 fused / baseline fingerprint similarity, and guarantees
     * the returned {@link By} resolves directly to the chosen element rather than DOM index 0.
     */
    private static MultiMatchResolution resolveExplicitCandidateLocator(
            WebDriver driver,
            ElementFingerprint baseline,
            Ellithium.core.ai.models.HealingHints hints,
            By candidateLocator,
            ShortlistMatch idxMatch) {
        java.util.List<WebElement> hits;
        try {
            hits = driver.findElements(candidateLocator);
        } catch (Exception e) {
            hits = null;
        }
        if (hits == null || hits.isEmpty()) {
            // Preserve compatibility with unit-test mocks that stub findElement() without findElements(),
            // without incurring a second implicit-wait cycle on real WebDriver sessions.
            if (isMockWebDriver(driver)) {
                try {
                    WebElement single = driver.findElement(candidateLocator);
                    return (single != null) ? new MultiMatchResolution(single, candidateLocator, null, false) : null;
                } catch (Exception ignored) {}
            }
            return null;
        }
        if (hits.size() == 1) {
            return new MultiMatchResolution(hits.get(0), candidateLocator, null, false);
        }

        if (idxMatch != null && idxMatch.element() != null) {
            for (WebElement el : hits) {
                if (el.equals(idxMatch.element())) {
                    By uniq = ensureUniqueLocatorForElement(
                            driver, baseline, el, candidateLocator, hits.get(0), idxMatch.locator());
                    return new MultiMatchResolution(el, uniq, idxMatch.attrs(), true);
                }
            }
        }

        java.util.List<WebElement> visibleHits = new java.util.ArrayList<>(hits.size());
        for (WebElement h : hits) {
            if (isDisplayedWithBox(h)) {
                visibleHits.add(h);
            }
        }
        java.util.List<WebElement> pool = visibleHits.isEmpty() ? hits : visibleHits;
        if (pool.size() == 1) {
            WebElement only = pool.get(0);
            By uniq = ensureUniqueLocatorForElement(driver, baseline, only, candidateLocator, hits.get(0), null);
            return new MultiMatchResolution(only, uniq, null, false);
        }

        java.util.Map<WebElement, Double> hintFusedByEl = new java.util.IdentityHashMap<>();
        java.util.List<Ellithium.core.ai.models.HealingHints.Tier2Candidate> topHints =
                (hints != null) ? hints.getTier2TopCandidates() : java.util.Collections.emptyList();
        if (topHints != null && !topHints.isEmpty()) {
            for (Ellithium.core.ai.models.HealingHints.Tier2Candidate tc : topHints) {
                if (tc.poolIdx() < 0) continue;
                try {
                    WebElement pEl = Ellithium.core.ai.dom.CandidateAttributeBatcher.getFromPool(driver, tc.poolIdx());
                    if (pEl != null) {
                        for (WebElement el : pool) {
                            if (el.equals(pEl)) {
                                hintFusedByEl.putIfAbsent(el, tc.fused());
                                break;
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        java.util.List<java.util.Map<String, Object>> batchAttrs = null;
        try {
            batchAttrs = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, pool);
        } catch (Exception ignored) {}

        int bestIdx = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < pool.size(); i++) {
            WebElement el = pool.get(i);
            java.util.Map<String, Object> attrs =
                    (batchAttrs != null && i < batchAttrs.size()) ? batchAttrs.get(i) : null;
            double sc = scoreMultiMatchElement(baseline, el, attrs, hintFusedByEl.get(el));
            if (sc > bestScore) {
                bestScore = sc;
                bestIdx = i;
            }
        }
        WebElement chosenEl = pool.get(bestIdx);
        java.util.Map<String, Object> bestAttrs =
                (batchAttrs != null && bestIdx < batchAttrs.size()) ? batchAttrs.get(bestIdx) : null;
        By uniq = ensureUniqueLocatorForElement(driver, baseline, chosenEl, candidateLocator, hits.get(0), null);
        Reporter.log(String.format(java.util.Locale.ROOT,
                "[TIER 3 - MultiMatch] Selected hit #%d/%d (visible=%d, score=%.3f) -> %s",
                bestIdx, hits.size(), visibleHits.size(), bestScore, uniq), LogLevel.DEBUG);
        return new MultiMatchResolution(chosenEl, uniq, bestAttrs, false);
    }

    private static By ensureUniqueLocatorForElement(
            WebDriver driver,
            ElementFingerprint baseline,
            WebElement targetEl,
            By fallbackMultiMatch,
            WebElement firstDomHit,
            By hintLocator) {
        if (fallbackMultiMatch != null && !(fallbackMultiMatch instanceof By.ByTagName)
                && resolvesUniquelyToTarget(driver, fallbackMultiMatch, targetEl)) {
            return fallbackMultiMatch;
        }
        if (hintLocator != null && !(hintLocator instanceof By.ByTagName)
                && resolvesUniquelyToTarget(driver, hintLocator, targetEl)) {
            return hintLocator;
        }
        By built = HealedLocatorBuilder.build(driver, targetEl, baseline);
        if (built != null && !(built instanceof By.ByTagName) && resolvesUniquelyToTarget(driver, built, targetEl)) {
            return built;
        }
        By cssPath = buildUniqueCssPathViaJs(driver, targetEl);
        if (cssPath != null && resolvesUniquelyToTarget(driver, cssPath, targetEl)) {
            return cssPath;
        }
        if (firstDomHit != null && firstDomHit.equals(targetEl)) {
            return fallbackMultiMatch;
        }
        if (built != null && !(built instanceof By.ByTagName) && resolvesTargetFirst(driver, built, targetEl)) {
            return built;
        }
        if (cssPath != null && resolvesTargetFirst(driver, cssPath, targetEl)) {
            return cssPath;
        }
        return fallbackMultiMatch;
    }

    private static By buildUniqueCssPathViaJs(WebDriver driver, WebElement targetEl) {
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js) || targetEl == null) return null;
        try {
            Object rawCss = js.executeScript(
                    Ellithium.core.ai.locators.LocatorTechniques.STRUCTURAL_PATH_FN
                    + " return __ellPath(arguments[0]);", targetEl);
            if (rawCss instanceof String css && !css.isBlank()) {
                return By.cssSelector(css);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static boolean resolvesUniquelyToTarget(WebDriver driver, By by, WebElement targetEl) {
        try {
            java.util.List<WebElement> check = driver.findElements(by);
            return check != null && check.size() == 1 && check.get(0).equals(targetEl);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean resolvesTargetFirst(WebDriver driver, By by, WebElement targetEl) {
        try {
            java.util.List<WebElement> check = driver.findElements(by);
            return check != null && !check.isEmpty() && check.get(0).equals(targetEl);
        } catch (Exception e) {
            return false;
        }
    }

    private static double scoreMultiMatchElement(
            ElementFingerprint baseline,
            WebElement el,
            java.util.Map<String, Object> attrs,
            Double hintFused) {
        double score = (hintFused != null) ? (1.0 + hintFused) : 0.0;
        if (baseline == null) {
            return score;
        }
        if (attrs != null && !attrs.isEmpty()) {
            String veto = checkHardSemanticVetoes(baseline, attrs);
            if (veto != null) {
                score -= 5.0;
            }
            score += baseline.scoreSimilarityUnclamped(attrs, null);
        } else {
            score += baseline.scoreSimilarity(el);
        }
        return score;
    }

    private static boolean isMockWebDriver(WebDriver driver) {
        if (driver == null) return false;
        if (driver.getClass().getName().contains("Mockito")) return true;
        try {
            return driver.manage() == null;    // only a stub returns no Options
        } catch (Exception e) {
            return false;                      // a real driver whose manage() fails is still a real driver: its matches are validated
        }
    }

    private static boolean isDisplayedWithBox(WebElement el) {
        try {
            if (el == null || !el.isDisplayed()) return false;
            org.openqa.selenium.Rectangle r = el.getRect();
            return r != null && r.getWidth() > 0 && r.getHeight() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private record ShortlistMatch(WebElement element, By locator, int rank, double score,
                                  java.util.Map<String, Object> attrs) {}

    private static ShortlistMatch resolveCandidateFromShortlist(
            WebDriver driver,
            Ellithium.core.ai.models.HealingHints hints,
            int requestedIdx) {
        if (hints == null || requestedIdx < 1) return null;
        java.util.List<Ellithium.core.ai.models.HealingHints.Tier2Candidate> top = hints.getTier2TopCandidates();
        if (top == null || top.isEmpty()) return null;

        Ellithium.core.ai.models.HealingHints.Tier2Candidate chosen = null;
        for (Ellithium.core.ai.models.HealingHints.Tier2Candidate tc : top) {
            if (tc.rank() == requestedIdx) {
                chosen = tc;
                break;
            }
        }
        if (chosen == null && requestedIdx <= top.size()) {
            chosen = top.get(requestedIdx - 1);
        }
        if (chosen == null) return null;

        WebElement el = null;
        if (chosen.poolIdx() >= 0) {
            try {
                el = Ellithium.core.ai.dom.CandidateAttributeBatcher.getFromPool(driver, chosen.poolIdx());
            } catch (Exception ignored) {}
        }

        By loc = parseLocatorHint(chosen.locatorHint());
        if (loc == null && chosen.attrs() != null) {
            loc = Ellithium.core.ai.models.HealingHints.compactLocatorFromAttrs(chosen.attrs());
        }
        if (el == null && loc != null) {
            try {
                java.util.List<WebElement> matches = driver.findElements(loc);
                if (matches != null && matches.size() > 1) {
                    Reporter.log("[TIER 3 - Shortlist] rejecting non-unique locator without pooled node ("
                            + matches.size() + " matches): " + loc, LogLevel.DEBUG);
                    return null;
                }
                if (matches != null && matches.size() == 1) {
                    el = matches.get(0);
                } else {
                    el = driver.findElement(loc);
                }
            } catch (Exception ignored) {
                el = null;
            }
        } else if (el != null && loc != null) {
            if (!isMockWebDriver(driver)) {
                boolean needsReconstruct = (loc instanceof By.ByTagName);
                if (!needsReconstruct) {
                    try {
                        java.util.List<WebElement> matches = driver.findElements(loc);
                        if (matches == null || matches.size() != 1 || !matches.get(0).equals(el)) {
                            needsReconstruct = true;
                        }
                    } catch (Exception ignored) {
                        needsReconstruct = true;
                    }
                }
                if (needsReconstruct) {
                    By unique = ensureUniqueLocatorForElement(driver, null, el, loc, null, null);
                    if (unique != null && !(unique instanceof By.ByTagName)) loc = unique;
                }
            }
        }
        if (el != null && loc == null) {
            try {
                By built = HealedLocatorBuilder.build(driver, el, null);
                if (built != null && !(built instanceof By.ByTagName)) {
                    loc = built;
                } else {
                    By cssPath = buildUniqueCssPathViaJs(driver, el);
                    loc = (cssPath != null) ? cssPath : ElementFingerprint.reconstructLocator(el);
                }
            } catch (Exception ignored) {}
        }
        if (el == null || loc == null) return null;
        return new ShortlistMatch(el, loc, chosen.rank(), chosen.fused(), chosen.attrs());
    }

    private static ShortlistMatch tryTier2Top1RecoveryFallback(
            WebDriver driver,
            Ellithium.core.ai.models.HealingHints hints,
            ElementFingerprint baseline) {
        if (hints == null) return null;
        java.util.List<Ellithium.core.ai.models.HealingHints.Tier2Candidate> top = hints.getTier2TopCandidates();
        if (top == null || top.isEmpty()) return null;
        Ellithium.core.ai.models.HealingHints.Tier2Candidate top1 = top.get(0);
        if (top1.fused() < 0.40) return null;

        ShortlistMatch match = resolveCandidateFromShortlist(driver, hints, top1.rank());
        if (match == null) return null;

        if (baseline != null) {
            java.util.Map<String, Object> candAttrs = extractCandidateAttrsForSafety(driver, match.element(), match.attrs());
            String veto = checkHardSemanticVetoes(baseline, candAttrs);
            if (veto != null) {
                Reporter.log("[TIER 3 - Recovery Fallback] rejected Top-1 (" + veto + ")", LogLevel.DEBUG);
                return null;
            }
            try {
                double matchScore = baseline.scoreSimilarity(match.element());
                if (matchScore > 0.0 && matchScore < AIConfigLoader.getTier3BaselineMatchFloor()) {
                    Reporter.log("[TIER 3 - Recovery Fallback] rejected Top-1 baseline mismatch (score="
                            + String.format(java.util.Locale.ROOT, "%.2f", matchScore) + ")", LogLevel.DEBUG);
                    return null;
                }
            } catch (Exception ignored) {}

            if (baseline.getTagName() != null && !baseline.getTagName().isBlank()) {
                try {
                    String cTag = match.element().getTagName();
                    if (cTag != null && !isTagTransitionCompatible(baseline, baseline.getTagName(), cTag, candAttrs, match.element())) {
                        Reporter.log("[TIER 3 - Recovery Fallback] rejected Top-1 incompatible tag <"
                                + baseline.getTagName() + "> vs <" + cTag + ">", LogLevel.DEBUG);
                        return null;
                    }
                } catch (Exception ignored) {}
            }
        }
        return match;
    }

    static By parseLocatorHint(String hintStr) {
        if (hintStr == null || hintStr.isBlank()) return null;
        String s = hintStr.trim();
        By direct = HealingResponseParser.parseByFromExpression(s);
        if (direct != null) return direct;
        int colon = s.indexOf(':');
        if (colon > 0 && s.startsWith("By.")) {
            String kind = s.substring(0, colon).trim();
            String val = s.substring(colon + 1).trim();
            if (!val.isEmpty()) {
                return switch (kind) {
                    case "By.id" -> By.id(val);
                    case "By.name" -> By.name(val);
                    case "By.cssSelector" -> By.cssSelector(val);
                    case "By.xpath" -> By.xpath(val);
                    case "By.className" -> By.className(val);
                    case "By.linkText" -> By.linkText(val);
                    case "By.partialLinkText" -> By.partialLinkText(val);
                    case "By.tagName" -> By.tagName(val);
                    default -> null;
                };
            }
        }
        return null;
    }

    static String toJavaByExpression(By by) {
        if (by == null) return "";
        String raw = by.toString().trim();
        int colon = raw.indexOf(':');
        if (colon <= 0 || !raw.startsWith("By.")) {
            return raw;
        }
        String kind = raw.substring(0, colon).trim();
        String val = raw.substring(colon + 1).trim();
        // a newline or tab inside an XPath must stay an escape, or the patched source no longer compiles
        return kind + "(\"" + escapeJava(val) + "\")";
    }

    // ──────────────────────── Cleanup ────────────────────────

    public static void cleanup() {
        llmProviderThread.remove();
        strategyThread.remove();
        LAST_HEAL_CONFIDENCE.remove();
        Ellithium.core.ai.dom.ExecutionTraceBuffer.clear();
        sourcePatchQueue.clearProposals();
        HealingContextBuilder.shutdownTier3Pool();
    }

    /** Returns the global healed cache (for use by BaseActions findWebElements). */
    public static ConcurrentHashMap<String, CachedLocator> getGlobalHealedCache() {
        return globalHealedCache;
    }
}

package Ellithium.Utilities.interactions;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.execution.listener.seleniumListener;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.NoAlertPresentException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Post-heal effect check (flag only). Learns what a click on a healthy locator does on a page (URL
 * origin+path after the click, whether a dialog opened, whether a window opened) and, when the same
 * locator is later clicked through a heal, compares the healed click's effect with the learned one.
 * A difference is logged as a suspicious heal and attached to the heal's telemetry record. It never
 * retries, rolls back or fails anything.
 *
 * <p>Cost: a click on a locator whose effect is already learned for the current page is a map lookup.
 * Learning reads the page state once before and once after the click (one script plus the window
 * handle count), at most twice per page and locator. A healed click is checked only when an effect was
 * learned for its original locator, with a bounded wait of {@value #CHECK_BUDGET_MS} ms.</p>
 */
final class ClickEffectMonitor {

    static final long CHECK_BUDGET_MS = 1500;
    static final long POLL_MS = 150;
    /** A learned "no visible effect" is confirmed only after this quiet period on a healed click. */
    static final long QUIET_MS = 450;
    private static final int MAX_RECORDS = 5000;
    private static final int MAX_FAILURES_PER_DRIVER = 3;
    /** The secret parameter names of PIIBoundary's URL rule (kept equal by ClickEffectMonitorRouteTest). */
    static final String SECRET_PARAM_NAMES_JS = "token|access_token|id_token|refresh_token|key|api_key|apikey|secret|client_secret"
            + "|auth|code|password|passwd|session|sessionid|sid|sig|signature|otp|jwt";

    private static final String STORE_FILE = Ellithium.config.management.ConfigContext.DEFAULT_OUTPUT_FOLDER
            + java.io.File.separator + "healing-click-effects.json";

    /**
     * Page state of the TOP document (URL and open dialogs) when it is readable (same origin), plus the dialogs of the current frame: a
     * click on an element healed into a child frame runs inside that frame, while the learned effect of the original element was read
     * in the top document. A cross-origin top falls back to the current document. The URL is origin + path (no query), plus a
     * hash-router route ({@code #/...} or {@code #!/...}); a route that carries a secret-named parameter is cut before it (the rule of
     * PIIBoundary.stripSecretFragment: learned effects are written to disk), any other route is kept whole.
     */
    private static final String STATE_JS =
            "var w=window;try{if(window.top!==window&&window.top.document)w=window.top;}catch(e){w=window;}"
            + "var SEL='dialog[open],[role=\"dialog\"],[aria-modal=\"true\"]';"
            + "function cnt(d){var n=0,s=d.querySelectorAll(SEL);for(var i=0;i<s.length;i++){if(s[i].getClientRects().length>0)n++;}return n;}"
            + "var n=cnt(w.document);if(w!==window)n+=cnt(document);"
            + "var L=w.location,h=L.hash||'',r=(h.indexOf('#/')===0||h.indexOf('#!/')===0)?h:'';"
            + "var sm=r?new RegExp('(?:^|[?&;/])(?:" + SECRET_PARAM_NAMES_JS + ")=','i').exec(r.substring(1)):null;"
            + "if(sm){var qi=r.indexOf('?'),c=sm.index+1;r=r.substring(0,(qi>=0&&qi<c)?qi:c);if(r==='#'||r==='#!')r='';}"
            + "return [L.protocol+'//'+L.host+L.pathname+r, n];";


    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Page state around a click. */
    record Snapshot(String url, int dialogs, int windows) {}

    /** What a click did. {@code url} is the page after the click (origin+path). */
    record Effect(String url, boolean navigated, boolean dialogOpened, boolean newWindow) {

        static Effect between(Snapshot before, Snapshot after) {
            return new Effect(after.url(), !java.util.Objects.equals(before.url(), after.url()),
                    after.dialogs() > before.dialogs(), after.windows() > before.windows());
        }

        boolean any() {
            return navigated || dialogOpened || newWindow;
        }

        /** Human-readable differences from {@code expected}; empty when the effects agree. */
        List<String> differencesFrom(Effect expected) {
            List<String> diffs = new ArrayList<>();
            if (expected.navigated() != navigated) {
                diffs.add(expected.navigated()
                        ? "expected navigation to " + expected.url() + " but stayed on " + url
                        : "expected to stay on the page but navigated to " + url);
            } else if (navigated && !java.util.Objects.equals(pageTemplate(expected.url()), pageTemplate(url))) {
                diffs.add("expected navigation to " + expected.url() + " but navigated to " + url);
            }
            if (expected.dialogOpened() != dialogOpened) {
                diffs.add(expected.dialogOpened() ? "expected a dialog to open but none did" : "a dialog opened unexpectedly");
            }
            if (expected.newWindow() != newWindow) {
                diffs.add(expected.newWindow() ? "expected a new window but none opened" : "a new window opened unexpectedly");
            }
            return diffs;
        }
    }

    /** A learned effect: how often it was observed, and whether observations disagreed. */
    record Learned(Effect effect, int observations, boolean unstable, long lastUsedEpochMs) {
        Learned(Effect effect, int observations, boolean unstable) { this(effect, observations, unstable, System.currentTimeMillis()); }

        Learned used() { return new Learned(effect, observations, unstable, System.currentTimeMillis()); }

        /** A visible effect is trusted at once; "nothing happened" only after two agreeing observations. */
        boolean usable() {
            return !unstable && (effect.any() || observations >= 2);
        }

        boolean settled() {
            return unstable || usable();
        }

        Learned observe(Effect seen) {
            if (unstable || settled()) return this;
            return seen.equals(effect) ? new Learned(effect, observations + 1, false) : new Learned(effect, observations, true);
        }
    }

    private record HealedTarget(String brokenLocator, String healedLocator) {}

    private static final Map<WebElement, HealedTarget> HEALED = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<WebDriver, String> LAST_PAGE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<WebDriver, Integer> FAILURES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final ConcurrentHashMap<String, Learned> LEARNED = new ConcurrentHashMap<>();
    /** Locators with at least one usable learned effect (any page): a healed click on any other locator costs nothing. */
    private static final java.util.Set<String> LEARNED_LOCATORS = ConcurrentHashMap.newKeySet();
    private static volatile boolean loaded;
    private static volatile boolean dirty;

    static {
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().daemon(false).name("click-effects-save")
                .unstarted(ClickEffectMonitor::save));
    }

    private ClickEffectMonitor() {}

    /** Remembers that {@code element} was produced by healing {@code brokenLocator}. O(1), heal paths only. */
    static void markHealed(WebElement element, By brokenLocator, By healedLocator) {
        if (element == null || brokenLocator == null) return;
        if (brokenLocator.equals(healedLocator)) return;   // the original locator resolved after all: not a heal
        HEALED.put(element, new HealedTarget(brokenLocator.toString(),
                healedLocator != null ? healedLocator.toString() : "(healed element)"));
    }

    /** Clicks {@code element} (resolved for {@code locator}), learning or checking the click's effect. */
    static void click(WebDriver driver, By locator, WebElement element) {
        HealedTarget healed = HEALED.get(element);
        if (!active(driver)) {
            element.click();
            return;
        }
        if (healed == null) {
            learnAround(driver, locator.toString(), element);
        } else {
            checkAround(driver, healed, element);
        }
    }

    private static boolean active(WebDriver driver) {
        HealingStrategy strategy = AIConfigLoader.getHealingStrategy();
        if (strategy == null || strategy == HealingStrategy.DISABLED || strategy == HealingStrategy.SUGGEST_ONLY) return false;
        if (!(driver instanceof JavascriptExecutor)) return false;
        // the global kill switch (~/.ellithium/ai-disable) turns every AI healing behaviour off, this check included
        if (!Ellithium.core.ai.healing.HealingOrchestrator.isHealingGloballyEnabled()) return false;
        Integer failures = FAILURES.get(driver);
        return failures == null || failures < MAX_FAILURES_PER_DRIVER;
    }

    private static void learnAround(WebDriver driver, String locatorKey, WebElement element) {
        ensureLoaded();
        String lastPage = LAST_PAGE.get(driver);
        if (lastPage != null) {
            Learned known = LEARNED.get(key(lastPage, locatorKey));
            if (known != null && known.settled()) {
                touch(key(lastPage, locatorKey));
                element.click();
                // Keep the page cursor in step without a round trip: a learned navigation predicts the next
                // page; an unstable effect forgets it so the next learning click reads the page again.
                if (known.unstable()) LAST_PAGE.remove(driver);
                else if (known.effect().navigated()) LAST_PAGE.put(driver, known.effect().url());
                return;
            }
        }
        if (LEARNED.size() >= MAX_RECORDS) {
            element.click();
            return;
        }
        Snapshot before = snapshot(driver);
        element.click();
        if (before == null) return;
        String k = key(before.url(), locatorKey);
        Learned known = LEARNED.get(k);
        if (known != null && known.settled()) {
            LAST_PAGE.put(driver, before.url());
            return;
        }
        // observe the click the way the check will: an effect is taken as soon as it shows, "nothing happened" only after the
        // same quiet window (was: one immediate read, so a navigation a few hundred ms later was learned as "no effect")
        Effect seen = awaitEffect(() -> snapshot(driver), before, new Effect(before.url(), false, false, false),
                QUIET_MS + POLL_MS, POLL_MS, QUIET_MS);
        if (seen == null) return;
        LAST_PAGE.put(driver, seen.url());
        learn(k, locatorKey, seen);
    }

    /** Marks a learned effect as used now (unused ones expire after the baseline TTL). */
    private static void touch(String key) {
        LEARNED.computeIfPresent(key, (k, v) -> v.used());
        dirty = true;
    }

    static void learn(String key, String locatorKey, Effect seen) {
        Learned updated = LEARNED.compute(key, (k, old) -> old == null ? new Learned(seen, 1, false) : old.observe(seen));
        if (updated.usable()) LEARNED_LOCATORS.add(locatorKey);
        dirty = true;
    }

    private static void checkAround(WebDriver driver, HealedTarget healed, WebElement element) {
        ensureLoaded();
        if (!LEARNED_LOCATORS.contains(healed.brokenLocator())) {
            element.click();
            return;
        }
        Snapshot before = snapshot(driver);
        element.click();
        if (before == null) return;
        Learned learned = LEARNED.get(key(before.url(), healed.brokenLocator()));
        if (learned == null || !learned.usable()) return;
        touch(key(before.url(), healed.brokenLocator()));
        Effect actual = awaitEffect(() -> snapshot(driver), before, learned.effect(), CHECK_BUDGET_MS, POLL_MS, QUIET_MS);
        if (actual == null) return;
        LAST_PAGE.put(driver, actual.url());
        List<String> diffs = actual.differencesFrom(learned.effect());
        if (diffs.isEmpty()) {
            HealingTelemetryStore.recordEffectCheck(healed.brokenLocator(), true, null);
            return;
        }
        String detail = String.join("; ", diffs) + " (page " + before.url() + ")";
        Reporter.log("[SUSPICIOUS HEAL] " + healed.brokenLocator() + " was healed to " + healed.healedLocator()
                + ", but the click behaved differently from the original element: " + detail, LogLevel.WARN);
        HealingTelemetryStore.recordEffectCheck(healed.brokenLocator(), false, detail);
        // a heal whose click behaves differently is never replayed from the healed-locator cache (the mismatch record above also
        // keeps it from being cached again): later lookups of this locator heal afresh
        String suffix = "##" + healed.brokenLocator();
        Ellithium.core.ai.healing.AISelfHealer.getGlobalHealedCache().keySet().removeIf(k -> k.endsWith(suffix));
    }

    /**
     * Polls the page state until it shows the expected effect (an expected "no effect" must hold for
     * {@code quietMs}) or the budget runs out. Returns the last observed effect, or null when the state
     * could never be read.
     */
    static Effect awaitEffect(Supplier<Snapshot> probe, Snapshot before, Effect expected,
                              long budgetMs, long pollMs, long quietMs) {
        long start = System.nanoTime();
        Effect last = null;
        while (true) {
            Snapshot now = probe.get();
            long elapsed = (System.nanoTime() - start) / 1_000_000L;
            if (now != null) {
                last = Effect.between(before, now);
                boolean agrees = last.differencesFrom(expected).isEmpty();
                if (agrees && (expected.any() || elapsed >= quietMs)) return last;
                if (!expected.any() && last.any()) return last;
            }
            if (elapsed + pollMs > budgetMs) return last;
            try {
                Thread.sleep(pollMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return last;
            }
        }
    }

    /**
     * Reads the page state, or returns null when it cannot be read safely. An open browser alert is
     * left untouched: a script would make the driver dismiss it.
     */
    private static Snapshot snapshot(WebDriver driver) {
        seleniumListener.suppressLogging();
        try {
            try {
                driver.switchTo().alert();
                return null;
            } catch (NoAlertPresentException expected) {
                // no alert: safe to run a script
            }
            Object raw = ((JavascriptExecutor) driver).executeScript(STATE_JS);
            if (!(raw instanceof List<?> list) || list.size() < 2) return fail(driver);
            String url = String.valueOf(list.get(0));
            int dialogs = list.get(1) instanceof Number n ? n.intValue() : 0;
            int windows = driver.getWindowHandles().size();
            FAILURES.remove(driver);
            return new Snapshot(url, dialogs, windows);
        } catch (RuntimeException e) {
            return fail(driver);
        } finally {
            seleniumListener.resumeLogging();
        }
    }

    private static Snapshot fail(WebDriver driver) {
        FAILURES.merge(driver, 1, Integer::sum);
        return null;
    }

    private static String key(String page, String locatorKey) {
        return pageTemplate(page) + "##" + locatorKey;
    }

    private static final java.util.regex.Pattern ID_SEGMENT = java.util.regex.Pattern.compile(
            "\\d+|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|(?=[0-9a-fA-F]*\\d)[0-9a-fA-F]{12,}");

    /**
     * Origin+path with id-like path segments (all digits, UUIDs, long hex) replaced by {id}, so /orders/123 and
     * /orders/456 share one learned effect instead of learning (and probing) every record page separately.
     */
    static String pageTemplate(String url) {
        if (url == null) return null;
        int scheme = url.indexOf("://");
        int pathStart = url.indexOf('/', scheme >= 0 ? scheme + 3 : 0);
        if (pathStart < 0) return url;
        String[] segs = url.substring(pathStart).split("/", -1);
        StringBuilder b = new StringBuilder(url.length()).append(url, 0, pathStart);
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) b.append('/');
            b.append(!segs[i].isEmpty() && ID_SEGMENT.matcher(segs[i]).matches() ? "{id}" : segs[i]);
        }
        return b.toString();
    }

    // ── persistence: learned effects survive across runs (a locator usually breaks between runs) ──

    private static boolean diskDisabled() {
        return Boolean.getBoolean(BaselineStore.DISABLE_DISK_PROPERTY);
    }

    private static void ensureLoaded() {
        if (loaded) return;
        synchronized (ClickEffectMonitor.class) {
            if (loaded) return;
            loaded = true;
            if (diskDisabled()) return;
            Path path = Paths.get(STORE_FILE);
            if (!Files.exists(path)) return;
            try (Reader reader = Files.newBufferedReader(path)) {
                Map<String, Learned> stored = GSON.fromJson(reader, new TypeToken<Map<String, Learned>>() {}.getType());
                if (stored == null) return;
                // effects of pages / locators not clicked for longer than the baseline TTL are dropped (0 = written before the TTL existed)
                long cutoff = System.currentTimeMillis()
                        - java.util.concurrent.TimeUnit.DAYS.toMillis(Math.max(1, Ellithium.core.ai.config.AIConfigLoader.getBaselineTtlDays()));
                for (Map.Entry<String, Learned> e : stored.entrySet()) {
                    Learned l = e.getValue();
                    if (e.getKey() == null || l == null || l.effect() == null) continue;
                    if (l.lastUsedEpochMs() > 0 && l.lastUsedEpochMs() < cutoff) { dirty = true; continue; }
                    LEARNED.putIfAbsent(e.getKey(), l);
                    int sep = e.getKey().indexOf("##");
                    if (l.usable() && sep >= 0) LEARNED_LOCATORS.add(e.getKey().substring(sep + 2));
                }
            } catch (Exception e) {
                Reporter.log("ClickEffectMonitor: could not load learned click effects (non-fatal): " + e.getMessage(), LogLevel.DEBUG);
            }
        }
    }

    private static void save() {
        if (!dirty || diskDisabled()) return;
        synchronized (ClickEffectMonitor.class) {
            try {
                Path path = Paths.get(STORE_FILE);
                Files.createDirectories(path.getParent());
                Path tmp = Files.createTempFile(path.getParent(), "healing-click-effects", ".tmp");
                try {
                    try (Writer writer = Files.newBufferedWriter(tmp)) {
                        GSON.toJson(new LinkedHashMap<>(new java.util.TreeMap<>(LEARNED)), writer);
                    }
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
                dirty = false;
            } catch (Exception ignored) {
                // persistence is best-effort
            }
        }
    }
}

package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.ai.reporting.AIHealingReporter;
import Ellithium.core.ai.spi.ElementHealingPort;
import Ellithium.core.ai.spi.HealingTier;
import Ellithium.core.ai.spi.Tier1AlgorithmicHealer;
import Ellithium.core.ai.spi.Tier2EnsembleHealer;
import Ellithium.core.ai.spi.Tier3LLMHealer;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.dom.InteractiveElements;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.By;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import Ellithium.core.ai.context.HealingContext;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;

public final class HealingOrchestrator implements ElementHealingPort {

    private static final java.nio.file.Path KILL_SWITCH_PATH =
            Paths.get(System.getProperty("user.home"), ".ellithium", "ai-disable");

    private static final HealingOrchestrator INSTANCE = new HealingOrchestrator(loadTiers());

    private static List<HealingTier> loadTiers() {
        List<HealingTier> tiers = new java.util.ArrayList<>(List.of(
                new Tier1AlgorithmicHealer(), new Tier2EnsembleHealer(), new Tier3LLMHealer()));
        try {
            for (HealingTier ext : java.util.ServiceLoader.load(HealingTier.class)) {
                if (ext.apiVersion() != 1) {
                    Reporter.log("[HEALING-SPI] Rejected external tier " + ext.getClass().getName()
                            + " — apiVersion=" + ext.apiVersion() + " (expected 1); "
                            + "update the implementation to match the current HealingTier contract",
                            LogLevel.WARN);
                    continue;
                }
                tiers.add(ext);
            }
        } catch (Exception ignored) {}
        return tiers;
    }

    private final List<HealingTier> tiers;

    HealingOrchestrator(List<HealingTier> tiers) {
        this.tiers = tiers.stream().sorted(Comparator.comparingInt(HealingTier::order)).toList();
    }

    public static HealingOrchestrator get() {
        return INSTANCE;
    }

    @Override
    public By getCachedLocator(WebDriver driver, By brokenLocator) {
        // SUGGEST_ONLY and DISABLED never apply a heal, so a cached heal must not be applied either
        HealingStrategy strategy = AIConfigLoader.getHealingStrategy();
        if (strategy == null || strategy == HealingStrategy.DISABLED || strategy == HealingStrategy.SUGGEST_ONLY) {
            return null;
        }
        By cached = AISelfHealer.getCachedHealedLocator(driver, brokenLocator);
        // the kill-switch file check runs only when there is something to apply
        return (cached != null && isHealingGloballyEnabled()) ? cached : null;
    }

    public static boolean isHealingGloballyEnabled() {
        return !Files.exists(KILL_SWITCH_PATH);
    }

    public HealOutcome heal(HealingRequest request) {
        HealingStrategy strategy = AIConfigLoader.getHealingStrategy();
        if (strategy == HealingStrategy.DISABLED) {
            return null;
        }
        if (!isHealingGloballyEnabled()) {
            Reporter.log("[AI] Kill switch active (~/.ellithium/ai-disable exists) — all healing disabled",
                    LogLevel.WARN);
            HealingTelemetryStore.record(0, request.brokenLocator().toString(), null, 0.0, false);
            return null;
        }

        HealingContext outer = HealingContext.isBound() ? HealingContext.current() : null;
        long timeoutMillis = AIConfigLoader.isTier3Enabled()
                ? Math.max(15_000L, (long) AIConfigLoader.getLlmHealMaxWaitMs() + 5_000L)
                : 15_000L;
        HealingContext fresh = freshContext(outer, request, timeoutMillis);
        if (fresh == null) {
            return doHeal(request, strategy, null);
        } else {
            HealingContext context = fresh;
            // healing probes the current DOM with many lookups that are expected to miss; a test's implicit wait would
            // make every miss block for the full timeout. Suspend it for the heal and restore it exactly afterwards.
            java.time.Duration implicitWait = suspendImplicitWait(request.driver());
            FramePosition position = callerFramePosition(request.driver());
            List<Long> callerFrames = position == null ? null : position.path();
            // no baseline: the tiers read the call site's intent (one field name, caller method) from the context
            if (request.baseline() == null) context = ColdIntent.enrich(context, request);
            final HealingContext boundContext = context;
            HealOutcome outcome = null;
            try {
                outcome = HealingContext.getWith(boundContext, () -> doHeal(request, strategy, position));
                return outcome;
            } finally {
                // the tiers search frames and return to the top document: with no heal, the caller's next step must still run
                // in the frame it was in
                if ((outcome == null || outcome.element() == null) && mayHaveLeftCallerFrame(position, request)) {
                    restoreCallerFrame(request.driver(), callerFrames);
                }
                restoreImplicitWait(request.driver(), implicitWait);
            }
        }
    }

    /**
     * The context a heal binds, or null when a heal is already in progress (it then runs inside that one). A context that only carries
     * the call site's intent (bound by the action layer) is not a heal in progress: its metadata moves into the fresh context.
     */
    static HealingContext freshContext(HealingContext outer, HealingRequest request, long timeoutMillis) {
        if (outer == null) return HealingContext.of(request, timeoutMillis);
        if (!Boolean.TRUE.equals(outer.metadata().get(ColdIntent.CARRIER_KEY))) return null;
        // the heal's own context is a heal in progress: the carrier mark must not travel with the intent (a nested lookup would
        // otherwise start a second heal instead of running inside this one)
        java.util.Map<String, Object> intent = new java.util.HashMap<>(outer.metadata());
        intent.remove(ColdIntent.CARRIER_KEY);
        return HealingContext.of(null, null, request.brokenLocator(), request.actionType(), timeoutMillis, java.util.Collections.unmodifiableMap(intent));
    }

    /**
     * Where the caller runs: the frame indexes from the top document down to the current browsing context (empty = top document) and the
     * number of frames of the top document (0 = a page without frames: no frame work at all).
     */
    record FramePosition(List<Long> path, int topFrames) {}

    /**
     * Frame indexes from the top document down to the current browsing context, followed by the top document's frame count (cross-origin
     * window proxies allow {@code parent}, {@code top}, {@code frames} and {@code length}); null = unknown.
     */
    private static final String FRAME_PATH_SCRIPT =
            "try{var p=[],w=window;while(w!==w.top){var u=w.parent,i=-1;"
            + "for(var k=0;k<u.frames.length;k++){if(u.frames[k]===w){i=k;break;}}"
            + "if(i<0)return null;p.unshift(i);w=u;}var n=-1;try{n=window.top.frames.length;}catch(e){n=-1;}p.push(n);return p;}catch(e){return null;}";

    /** The caller's frame position; null when unknown or not a web page. */
    static FramePosition callerFramePosition(org.openqa.selenium.WebDriver driver) {
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js)) return null;
        if (!Ellithium.core.ai.DriverProfile.detect(driver).supportsDomJs()) return null;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            return parseFramePosition(js.executeScript(FRAME_PATH_SCRIPT));
        } catch (Exception e) {
            return null;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /** Parses {@link #FRAME_PATH_SCRIPT}'s result: path indexes then the top frame count (unknown count = treated as "has frames"). */
    static FramePosition parseFramePosition(Object raw) {
        if (!(raw instanceof List<?> l) || l.isEmpty()) return null;
        List<Long> path = new java.util.ArrayList<>(l.size() - 1);
        for (int i = 0; i < l.size(); i++) {
            if (!(l.get(i) instanceof Number n)) return null;
            if (i < l.size() - 1) path.add(n.longValue());
            else return new FramePosition(List.copyOf(path), n.intValue() < 0 ? Integer.MAX_VALUE : n.intValue());
        }
        return null;
    }

    /**
     * Whether a heal can have moved the driver out of the caller's document: never on a page without frames whose caller is in the top
     * document and whose baseline names no frame (the restore would only cost a round trip there).
     */
    private static boolean mayHaveLeftCallerFrame(FramePosition position, HealingRequest request) {
        if (position == null) return true;
        if (!position.path().isEmpty() || position.topFrames() != 0) return true;
        return request.baseline() != null && request.baseline().isInsideIframe();
    }

    private static void restoreCallerFrame(org.openqa.selenium.WebDriver driver, List<Long> path) {
        if (driver == null || path == null) return;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            driver.switchTo().defaultContent();
            for (Long i : path) driver.switchTo().frame(i.intValue());
        } catch (Exception e) {
            Reporter.log("[AI] could not return to the caller's frame after an unsuccessful heal: " + e.getMessage(), LogLevel.WARN);
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /**
     * The page may finish rendering while a heal runs (late SPA content): when the broken locator now finds exactly one element,
     * that element is the answer and no heal is applied. Checked only when the caller is in the top document and the baseline
     * is not inside a frame, so the locator runs in the caller's own context. One lookup per applied heal.
     */
    private static WebElement lateRenderedOriginal(HealingRequest request, List<Long> callerFrames) {
        if (callerFrames == null || !callerFrames.isEmpty()) return null;
        if (request.baseline() != null && request.baseline().isInsideIframe()) return null;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            List<WebElement> now = request.driver().findElements(request.brokenLocator());
            return now.size() == 1 ? now.get(0) : null;
        } catch (Exception e) {
            return null;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    private HealOutcome lateRenderedOutcome(HealingRequest request, WebElement original) {
        Reporter.log("[AI] " + request.brokenLocator() + " resolved on its own while healing (late page render) — no heal applied",
                LogLevel.INFO_BLUE);
        return HealOutcome.of(original, request.brokenLocator(), 1.0, 0);
    }

    /** Sets the implicit wait to zero if it is non-zero and returns the previous value (null when nothing changed). */
    private static java.time.Duration suspendImplicitWait(org.openqa.selenium.WebDriver driver) {
        if (driver == null) return null;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            java.time.Duration current = driver.manage().timeouts().getImplicitWaitTimeout();
            if (current == null || current.isZero() || current.isNegative()) return null;
            driver.manage().timeouts().implicitlyWait(java.time.Duration.ZERO);
            return current;
        } catch (Exception e) {
            return null;   // driver without timeout introspection: behave exactly as before
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    private static void restoreImplicitWait(org.openqa.selenium.WebDriver driver, java.time.Duration previous) {
        if (previous == null) return;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            driver.manage().timeouts().implicitlyWait(previous);
        } catch (Exception e) {
            Reporter.log("[AI] could not restore the implicit wait after healing: " + e.getMessage(), LogLevel.WARN);
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    private static final double BROAD_POOL_RETRY_FLOOR = 0.55;

    private record CandidateMatch(HealingTier tier, WebElement element, By locator, double score) {}

    private HealOutcome doHeal(HealingRequest request, HealingStrategy strategy, FramePosition position) {
        List<Long> callerFrames = position == null ? null : position.path();
        try {
            List<HealingTier> localTiers = new java.util.ArrayList<>();
            List<HealingTier> remoteTiers = new java.util.ArrayList<>();
            for (HealingTier tier : tiers) {
                if (!tier.isAvailable()) continue;
                if (tier.order() <= 2) localTiers.add(tier);
                else remoteTiers.add(tier);
            }

            // a cached heal whose element lives in another frame: one switch and one lookup instead of a full heal
            AISelfHealer.CachedLocator framed = framedEntryFor(strategy, position, request.driver(), request.brokenLocator());
            if (framed != null) {
                HealOutcome reused = reuseFramedHeal(request.driver(), position, framed.newLocator, framed.framePath,
                        framed.frameIdentity, framed.score);
                if (reused != null) return reused;
            }

            CandidateMatch match = evaluateLocal(request, localTiers);
            boolean inCallerContext = match != null;
            if (match == null) match = evaluateOtherFrames(request, localTiers, position);
            if (match != null) {
                // the late-render check runs the broken locator where the caller runs it: only for a heal in the caller's own document
                WebElement late = inCallerContext ? lateRenderedOriginal(request, callerFrames) : null;
                return late != null ? lateRenderedOutcome(request, late) : finalizeMatch(request, strategy, match);
            }

            CandidateMatch remoteMatch = evaluateTierGroup(remoteTiers, request);
            if (remoteMatch != null) {
                WebElement late = lateRenderedOriginal(request, callerFrames);
                return late != null ? lateRenderedOutcome(request, late) : finalizeMatch(request, strategy, remoteMatch);
            }

            Reporter.log("[AI] All healing tiers exhausted for " + request.brokenLocator()
                    + ". Known limitations: elements inside <iframe> (switch frame context before the"
                    + " action) and inside Shadow DOM roots (use CSS ::part() or pierce selector)"
                    + " are not reachable by standard WebDriver and will not heal.", LogLevel.DEBUG);
            return null;
        } finally {
            CandidateAttributeBatcher.clearPool(request.driver());
        }
    }

    /** Most other documents (frames, or the top document for a caller inside a frame) searched after the caller's own found no heal. */
    static final int MAX_FRAMES_SEARCHED = 6;
    /** Frame levels searched below the caller's own document (and below the top document for the rest of the frame tree). */
    static final int MAX_FRAME_DEPTH = 2;

    /**
     * Visible same-origin frames of the page as index paths from the top document (run in the top document), depth-first in document order,
     * at most {@code arguments[0]} levels deep. A frame whose document cannot be read (cross-origin: SecurityError) is skipped with its
     * subtree; a frame smaller than 50 x 50 px, hidden or inside a hidden frame is skipped too.
     */
    static final String FRAME_TREE_SCRIPT = """
            var maxDepth = arguments[0], out = [];
            function shown(fe) {
              try {
                var r = fe.getBoundingClientRect(), cs = fe.ownerDocument.defaultView.getComputedStyle(fe);
                return r.width >= 50 && r.height >= 50 && cs.display !== 'none' && cs.visibility !== 'hidden';
              } catch (e) { return false; }
            }
            function walk(win, path, depth) {
              if (depth >= maxDepth || out.length >= 64) return;
              var n = 0;
              try { n = win.frames.length; } catch (e) { return; }
              for (var k = 0; k < n && out.length < 64; k++) {
                var fw = win.frames[k], fe = null, doc = null;
                try { fe = fw.frameElement; doc = fw.document; } catch (e) { continue; }
                if (!fe || !doc || !doc.documentElement || !shown(fe)) continue;
                var p = path.concat([k]);
                out.push(p);
                walk(fw, p, depth + 1);
              }
            }
            walk(window, [], 0);
            return out;
            """;

    /**
     * The local tiers in the page's other documents after the caller's own document produced no heal: the same tiers, gates and
     * abstentions run inside each visible same-origin frame (and in the top document when the caller is inside a frame), nearest first:
     * the caller's descendant frames, then the rest of the frame tree by tree distance, document order breaking ties; at most
     * {@link #MAX_FRAMES_SEARCHED} documents, {@link #MAX_FRAME_DEPTH} levels below the caller's document. The first accepted heal wins and
     * the driver stays in its document (where the element lives); the action layer returns the caller to its own frame after the action
     * through the frame-return holder in the heal's metadata. Without a heal the driver is back in the caller's frame before any other tier
     * runs. Only for a heal without a baseline: a baseline records the document its element lived in (the tiers enter a recorded frame
     * themselves), so a warm heal never searches other documents (warm accept / abstain stays exactly as it was, and an absent target is
     * not given six more documents to be over-healed into). Skipped entirely on a page without frames (known from the caller-position
     * script every heal already runs) and when the caller's position is unknown. A lost browser session ends the
     * heal (rethrown); a frame that detached, navigated or went stale meanwhile is skipped. Each document's candidate pool is released
     * before leaving it.
     */
    private CandidateMatch evaluateOtherFrames(HealingRequest request, List<HealingTier> localTiers, FramePosition position) {
        if (position == null || position.topFrames() == 0 || localTiers.isEmpty()) return null;
        if (request.baseline() != null) return null;
        WebDriver driver = request.driver();
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js) || HealingContext.isCurrentExpired()) return null;
        List<Long> caller = position.path();
        CandidateAttributeBatcher.clearPool(driver);                      // the caller document's pool, before leaving it
        List<List<Long>> targets;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            driver.switchTo().defaultContent();
            targets = searchOrder(caller, parseFrameTree(js.executeScript(FRAME_TREE_SCRIPT, caller.size() + MAX_FRAME_DEPTH)));
        } catch (org.openqa.selenium.WebDriverException e) {
            if (isSessionLost(e)) throw e;
            restoreCallerFrame(driver, caller);
            return null;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
        for (int i = 0; i < targets.size() && !HealingContext.isCurrentExpired(); i++) {
            List<Long> target = targets.get(i);
            try {
                switchToPath(driver, target);
                request.hints().resetForBroadPoolRetry();
                request.hints().setForceBroadPool(false);
                CandidateMatch m = evaluateLocal(request, localTiers);
                if (m != null) {
                    Reporter.log("[AI] " + request.brokenLocator() + " healed in another document of the page (frame path "
                            + (target.isEmpty() ? "top" : target) + ", " + (i + 1) + " of " + targets.size() + " searched)", LogLevel.INFO_BLUE);
                    noteFrameReturn(caller);
                    return m;
                }
            } catch (org.openqa.selenium.WebDriverException e) {
                if (isSessionLost(e)) throw e;
                // the frame detached, navigated or went stale while it was searched: skipped
            } finally {
                CandidateAttributeBatcher.clearPool(driver);
            }
        }
        restoreCallerFrame(driver, caller);
        return null;
    }

    /** Index paths of {@link #FRAME_TREE_SCRIPT}'s result (malformed entries dropped). */
    static List<List<Long>> parseFrameTree(Object raw) {
        List<List<Long>> out = new java.util.ArrayList<>();
        if (!(raw instanceof List<?> l)) return out;
        outer:
        for (Object o : l) {
            if (!(o instanceof List<?> p) || p.isEmpty()) continue;
            List<Long> path = new java.util.ArrayList<>(p.size());
            for (Object i : p) {
                if (!(i instanceof Number n) || n.longValue() < 0) continue outer;
                path.add(n.longValue());
            }
            out.add(List.copyOf(path));
        }
        return out;
    }

    /**
     * The documents to search after the caller's own, nearest first: the caller's descendant frames (at most {@link #MAX_FRAME_DEPTH} levels
     * below it), then every other document by tree distance from the caller (the top document included when the caller is inside a
     * frame), document order breaking ties; the caller's own document never; at most {@link #MAX_FRAMES_SEARCHED}.
     */
    static List<List<Long>> searchOrder(List<Long> caller, List<List<Long>> frames) {
        List<List<Long>> all = new java.util.ArrayList<>();
        if (!caller.isEmpty()) all.add(List.of());
        for (List<Long> f : frames) {
            if (f.equals(caller)) continue;
            boolean descendant = f.size() > caller.size() && f.subList(0, caller.size()).equals(caller);
            if (descendant && f.size() - caller.size() > MAX_FRAME_DEPTH) continue;
            all.add(f);
        }
        java.util.Map<List<Long>, Integer> order = new java.util.HashMap<>();
        for (int i = 0; i < all.size(); i++) order.put(all.get(i), i);
        all.sort(Comparator.<List<Long>>comparingInt(f -> isDescendant(f, caller) ? 0 : 1)
                .thenComparingInt(f -> treeDistance(caller, f))
                .thenComparingInt(order::get));
        return all.size() > MAX_FRAMES_SEARCHED ? List.copyOf(all.subList(0, MAX_FRAMES_SEARCHED)) : all;
    }

    private static boolean isDescendant(List<Long> f, List<Long> caller) {
        return f.size() > caller.size() && f.subList(0, caller.size()).equals(caller);
    }

    private static int treeDistance(List<Long> a, List<Long> b) {
        int common = 0;
        while (common < a.size() && common < b.size() && a.get(common).equals(b.get(common))) common++;
        return (a.size() - common) + (b.size() - common);
    }

    private static void switchToPath(WebDriver driver, List<Long> path) {
        driver.switchTo().defaultContent();
        for (Long i : path) driver.switchTo().frame(i.intValue());
    }

    private static List<Long> framePathOf(FramePosition p) {
        return p == null ? null : p.path();
    }

    /**
     * Replays a cached iframe heal: enters the healed element's frame (no switch when the caller is already in it), checks that the frame
     * is still the document the heal was cached in (same top frame count, window name and origin + path: an index alone names another
     * document once a frame is inserted above it), and accepts the cached locator only when it finds exactly one element there (the
     * action layer returns the caller to its own frame afterwards). Otherwise the driver is put back in the caller's frame and null
     * returned (the full heal runs). A lost session is rethrown.
     */
    /**
     * The cached iframe heal to replay, or null. Never under SUGGEST_ONLY (which applies no heal): decided before any frame switch, so a
     * lookup outside an action is never left in another frame.
     */
    static AISelfHealer.CachedLocator framedEntryFor(HealingStrategy strategy, FramePosition position, WebDriver driver, By broken) {
        if (position == null || strategy == null || strategy == HealingStrategy.SUGGEST_ONLY || strategy == HealingStrategy.DISABLED) {
            return null;
        }
        return AISelfHealer.framedCacheEntry(driver, broken);
    }

    static HealOutcome reuseFramedHeal(WebDriver driver, FramePosition caller, By locator, List<Long> framePath, String identity,
                                       double score) {
        if (caller == null || locator == null || framePath == null || identity == null) return null;
        boolean sameFrame = framePath.equals(caller.path());
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            if (!sameFrame) switchToPath(driver, framePath);
            if (identity.equals(frameIdentity(driver))) {
                List<WebElement> found = driver.findElements(locator);
                if (found.size() == 1) {
                    if (!sameFrame) noteFrameReturn(caller.path());
                    Reporter.log("[AI] reused the cached heal " + locator + " in its frame " + framePath, LogLevel.INFO_BLUE);
                    return HealOutcome.of(found.get(0), locator, score, 1);
                }
            }
        } catch (org.openqa.selenium.WebDriverException e) {
            if (isSessionLost(e)) throw e;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
        if (!sameFrame) restoreCallerFrame(driver, caller.path());
        return null;
    }

    /**
     * The current document's identity as a frame: the top document's frame count, the frame's window name (capped) and its origin + path
     * (no query or fragment). Readable inside cross-origin frames.
     */
    private static final String FRAME_IDENTITY_SCRIPT =
            "try{var n=-1;try{var t=window.top;n=t.frames.length;}catch(e){n=-1;}var L=window.location;"
            + "return [n,String(window.name||'').substring(0,200),L.protocol+'//'+L.host+L.pathname];}catch(e){return null;}";

    /** The current frame's identity ({@link #FRAME_IDENTITY_SCRIPT}); null when unknown. */
    static String frameIdentity(WebDriver driver) {
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js)) return null;
        try {
            return frameIdentityOf(js.executeScript(FRAME_IDENTITY_SCRIPT));
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String frameIdentityOf(Object raw) {
        if (!(raw instanceof List<?> l) || l.size() != 3 || !(l.get(0) instanceof Number n)) return null;
        return n.longValue() + "|" + l.get(1) + "|" + Ellithium.core.ai.security.PIIBoundary.redactUrl(String.valueOf(l.get(2)));
    }

    /** Tells the action layer (through the heal's metadata) which frame the caller was in, so it returns there after the action. */
    @SuppressWarnings("unchecked")
    private static void noteFrameReturn(List<Long> callerFrames) {
        Object holder = HealingContext.currentOptional().map(c -> c.metadata().get(ColdIntent.FRAME_RETURN_KEY)).orElse(null);
        if (holder instanceof java.util.concurrent.atomic.AtomicReference<?> ref) {
            ((java.util.concurrent.atomic.AtomicReference<List<Long>>) ref).set(List.copyOf(callerFrames));
        }
    }

    /** Tiers 1-2 with the narrow -> broad pool retry for narrow-harvest actions. */
    private CandidateMatch evaluateLocal(HealingRequest request, List<HealingTier> localTiers) {
        CandidateMatch match = evaluateTierGroup(localTiers, request);
        // a Tier-2 heal from a narrow pool of ONE candidate passed its margin check by default (no runner-up): the broad pool decides
        boolean loneNarrowCandidate = match != null && match.tier().order() == 2 && request.hints().getTier2PoolSize() == 1;
        if ((match == null || (match.tier().order() > 1 && match.score() < BROAD_POOL_RETRY_FLOOR) || loneNarrowCandidate)
                && isNarrowHarvestAction(request.actionType(), request.baseline())
                && !request.hints().isForceBroadPool()
                && !HealingContext.isCurrentExpired()) {
            request.hints().resetForBroadPoolRetry();
            request.hints().setForceBroadPool(true);
            CandidateMatch broadMatch = evaluateTierGroup(localTiers, request);
            if (loneNarrowCandidate) {
                match = broadMatch;
            } else if (broadMatch != null && (match == null
                    || broadMatch.score() >= BROAD_POOL_RETRY_FLOOR
                    || broadMatch.score() > match.score() + 0.05)) {
                match = broadMatch;
            }
        }
        return match;
    }

    private CandidateMatch evaluateTierGroup(List<HealingTier> group, HealingRequest request) {
        for (HealingTier tier : group) {
            if (!tier.isAvailable()) continue;
            if (HealingContext.isCurrentExpired()) {
                Reporter.log("[AI] Healing deadline expired before tier " + tier.order(), LogLevel.WARN);
                break;
            }
            CandidateMatch match = evaluateTierCandidate(tier, request);
            if (match != null) return match;
        }
        return null;
    }

    private static boolean isNarrowHarvestAction(String actionType, ElementFingerprint baseline) {
        SemanticLocatorResolver.ElementCategory semCat = SemanticLocatorResolver.categorizeAction(actionType);
        if (semCat == null) return false;
        if (semCat == SemanticLocatorResolver.ElementCategory.SELECT) return true;
        if (semCat == SemanticLocatorResolver.ElementCategory.CHECK) {
            String actLower = (actionType != null) ? actionType.toLowerCase(java.util.Locale.ROOT) : "";
            return actLower.contains("check") || actLower.contains("radio")
                    || actLower.contains("switch") || actLower.equals("iselementselected");
        }
        if (semCat == SemanticLocatorResolver.ElementCategory.TYPE) {
            return baseline == null || ElementFingerprint.isEditableControl(
                    baseline.getTagName(), baseline.getType(), baseline.getRole());
        }
        return false;
    }

    private CandidateMatch evaluateTierCandidate(HealingTier tier, HealingRequest request) {
        HealingTelemetryStore.markAttemptStart();
        HealOutcome raw = executeTierSafe(tier, request);
        if (raw == null || raw.element() == null) return null;
        // tiers search inside the baseline's iframe chain and return to the top document; the candidate
        // lives in that frame, so re-enter it before validation, locator reconstruction and the caller's action
        ElementFingerprint frameBaseline = request.baseline();
        if (frameBaseline != null && frameBaseline.isInsideIframe()) {
            frameBaseline.enterIframeContext(request.driver());
        }

        double rawScore = raw.score();
        if (Double.isNaN(rawScore) || rawScore <= 0.0) return null;
        double minThreshold = tier.order() == 2
                ? AIConfigLoader.getOnnxSimilarityThreshold()
                : AIConfigLoader.getConfidenceThreshold();
        if (tier.order() > 1 && rawScore < minThreshold) return null;

        // local tiers: settle the nesting level first (a same-text wrapper / inner node that matches the baseline better), then the action's
        // compatibility rules below have the last word
        WebElement levelled = tier.order() <= 2
                ? resolveNestingLevel(raw.element(), request.actionType(), request.baseline(), request.driver())
                : raw.element();
        WebElement resolved = resolveInteractiveElement(
                levelled, request.actionType(), request.baseline(), "TIER " + tier.order(), request.driver());
        if (resolved == null) return null;

        By locator = (resolved == raw.element() && raw.reconstructedLocator() != null)
                ? raw.reconstructedLocator()
                : reconstructBest(request.driver(), resolved, request.baseline());

        if (locator != null && locator.equals(request.brokenLocator())) return null;
        if (locator != null && Ellithium.core.ai.HardNegativeStore.isHardNegative(request.brokenLocator().toString(), locator.toString())) {
            Reporter.log("[AI] Candidate " + locator + " is a known hard-negative for "
                    + request.brokenLocator() + " — rejecting heal", LogLevel.WARN);
            return null;
        }

        WebElement guarded = guardStaleHeal(request.driver(), resolved, request.baseline(), locator);
        if (guarded == null) return null;
        return new CandidateMatch(tier, guarded, locator, rawScore);
    }

    private HealOutcome finalizeMatch(HealingRequest request, HealingStrategy strategy, CandidateMatch match) {
        persistAndRecordHeal(match.tier(), request, match.locator(), match.element(), match.score());

        if (strategy == HealingStrategy.SUGGEST_ONLY) {
            Reporter.log("[AI SUGGESTION] Locator " + request.brokenLocator() + " could be healed to: "
                    + match.locator() + " (score " + String.format("%.2f", match.score())
                    + " via TIER " + match.tier().order() + ")", LogLevel.INFO_YELLOW);
            return null;
        }
        return new HealOutcome(match.element(), match.locator(), match.score(), match.tier().order());
    }

    /** True when {@code locator} finds exactly one element now (one lookup; false when it cannot be checked). */
    private static boolean uniqueOnPage(org.openqa.selenium.WebDriver driver, By locator) {
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            return driver.findElements(locator).size() == 1;
        } catch (Exception e) {
            return false;
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /** The browser session is gone: nothing on the page can be read any more. */
    private static boolean isSessionLost(Throwable e) {
        return e instanceof org.openqa.selenium.NoSuchSessionException
                || e instanceof org.openqa.selenium.SessionNotCreatedException
                || e instanceof org.openqa.selenium.remote.UnreachableBrowserException
                || e instanceof org.openqa.selenium.remote.NoSuchDriverException;
    }

    private static HealOutcome executeTierSafe(HealingTier tier, HealingRequest request) {
        HealOutcome raw = null;
        try {
            raw = tier.heal(request);
        } catch (Throwable e) {
            // no tier can heal on a dead browser session, and the LLM tier would be asked with an empty page: end the heal
            // with the session failure; VM errors (out of memory, stack overflow) are never swallowed. Every other failure,
            // including a missing native library, still falls through to the next tier as before.
            if (e instanceof VirtualMachineError vme) throw vme;
            if (isSessionLost(e)) {
                Reporter.log("[TIER " + tier.order() + "] browser session lost (" + e.getClass().getSimpleName()
                        + ") — healing stopped", LogLevel.WARN);
                throw (RuntimeException) e;
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            Reporter.log("[TIER " + tier.order() + "] heal raised " + e.getClass().getSimpleName()
                    + " — falling through", LogLevel.WARN);
            Reporter.log("[TIER " + tier.order() + "] cause: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getName()),
                    LogLevel.DEBUG);
            if (!HealingTelemetryStore.wasRecordedSinceMark()) {
                HealingTelemetryStore.record(tier.order(), request.brokenLocator().toString(),
                        null, 0.0, false, null, null, "backstop-exception");
            }
            return null;
        }

        if (!HealingTelemetryStore.wasRecordedSinceMark()) {
            HealingTelemetryStore.record(tier.order(), request.brokenLocator().toString(), null, 0.0,
                    raw != null && raw.element() != null, null, null, "backstop");
        }
        return raw;
    }

    private static void persistAndRecordHeal(HealingTier tier, HealingRequest request, By locator,
                                              WebElement guarded, double score) {
        // a heal inside the baseline's own frame records that frame, so later lookups go straight there (see reuseFramedHeal)
        java.util.List<Long> healedFrame = request.baseline() != null && request.baseline().isInsideIframe()
                ? framePathOf(callerFramePosition(request.driver())) : null;
        String healedFrameIdentity = null;
        if (healedFrame != null) {
            Ellithium.core.execution.listener.seleniumListener.suppressLogging();
            try {
                healedFrameIdentity = frameIdentity(request.driver());
            } finally {
                Ellithium.core.execution.listener.seleniumListener.resumeLogging();
            }
        }
        AISelfHealer.cacheHealedLocator(request.driver(), request.brokenLocator(),
                locator, score, request.fieldName(), healedFrame, healedFrameIdentity);

        if (!tier.persistsOwnHeal()) {
            BaselineStore.capture(request.driver(), request.brokenLocator(), guarded,
                    score, tier.order());

            HealingContextBuilder.SourceLocation srcLoc =
                    HealingContextBuilder.resolveSourceLocation(request.stackTrace());

            if (locator != null && uniqueOnPage(request.driver(), locator)) {
                // only a locator that finds exactly this one element is written into the source (a multi-match locator
                // would act on whichever element comes first in a later run)
                AISelfHealer.queueSourcePatch(request.brokenLocator(), locator,
                        srcLoc, score, tier.order(), AISelfHealer.pageContext(request.driver()));
            } else if (locator != null) {
                Reporter.log("[AI] " + locator + " matches more than one element — healed for this run, not patched into source",
                        LogLevel.INFO_YELLOW);
            }

            String expr = locator != null ? AISelfHealer.byToJavaExpression(locator) : null;
            if (expr == null && locator != null) expr = locator.toString();
            AIHealingReporter.queueChange(
                    srcLoc != null && srcLoc.filePath != null ? srcLoc.filePath : "unknown",
                    request.brokenLocator().toString(),
                    new HealingResult(expr != null ? expr : "unknown",
                            score, "[TIER " + tier.order() + "]"),
                    srcLoc != null ? srcLoc.className : null,
                    srcLoc != null ? srcLoc.methodName : null,
                    request.actionType(),
                    srcLoc != null ? srcLoc.lineNumber : 0);
        }
    }

    /**
     * Nesting-level check for an accepted local heal, in one script: among the healed element, its two nearest ancestors and its descendants
     * up to two levels that are displayed and show exactly the same visible text (the same region of the page), return the one whose tag,
     * parent tag and index among its siblings match the baseline strictly better than the healed element; a tie between alternatives keeps
     * the healed element. Runs only when the baseline recorded its slot (parent tag and child index): a tag alone cannot tell the levels of
     * a nested same-text region apart. Never runs for text-entry, dropdown or check actions (their own rules pick the control), or where
     * the page cannot run DOM scripts. Accept / abstain is unchanged: only the level of an already accepted heal can move.
     */
    static WebElement resolveNestingLevel(WebElement healed, String actionType, ElementFingerprint baseline, WebDriver driver) {
        if (healed == null || baseline == null || baseline.getTagName() == null || baseline.getTagName().isBlank()) return healed;
        if (InteractiveElements.isTextInputAction(actionType) || InteractiveElements.isNativeSelectAction(actionType)) return healed;
        String act = actionType == null ? "" : actionType.toLowerCase(java.util.Locale.ROOT);
        if (act.contains("check") || act.contains("radio") || act.contains("switch") || act.contains("selected")) return healed;
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor js) || !Ellithium.core.ai.DriverProfile.detect(driver).supportsDomJs()) return healed;
        String parentTag = baseline.getParentTag();
        if (parentTag == null || parentTag.isBlank() || baseline.getChildIndex() < 0) return healed;
        try {
            Object r = js.executeScript(NESTING_LEVEL_SCRIPT, healed, baseline.getTagName().toLowerCase(java.util.Locale.ROOT),
                    parentTag.toLowerCase(java.util.Locale.ROOT), baseline.getChildIndex());
            if (r instanceof WebElement better) {
                Reporter.log("[AI] nesting level: moved the heal to the " + baseline.getTagName()
                        + " level that matches the baseline (same visible text)", LogLevel.INFO_BLUE);
                return better;
            }
        } catch (RuntimeException ignored) {
            // the healed element stays as it is
        }
        return healed;
    }

    static final String NESTING_LEVEL_SCRIPT = """
            var e = arguments[0], bt = arguments[1], bp = arguments[2], bi = arguments[3];
            function norm(s) { return (s || '').replace(/\\s+/g, ' ').trim().toLowerCase(); }
            function shown(x) { var b = x.getBoundingClientRect(); return b.width > 0 && b.height > 0; }
            function score(x) {
              var s = 0, p = x.parentElement;
              if (x.tagName.toLowerCase() === bt) s += 2;
              if (bp && p && p.tagName.toLowerCase() === bp) s += 1;
              if (bi >= 0 && p && Array.prototype.indexOf.call(p.children, x) === bi) s += 1;
              return s;
            }
            var text = norm(e.innerText);
            if (!text) return null;
            var alts = [], p = e.parentElement;
            for (var d = 0; d < 2 && p && p.tagName !== 'BODY' && p.tagName !== 'HTML'; d++) { alts.push(p); p = p.parentElement; }
            var level = [e];
            for (var depth = 0; depth < 2 && alts.length < 80; depth++) {
              var next = [];
              for (var i = 0; i < level.length; i++) for (var c = level[i].firstElementChild; c; c = c.nextElementSibling) { next.push(c); alts.push(c); }
              level = next;
            }
            var own = score(e), best = null, bestScore = own, n = 0;
            for (var k = 0; k < alts.length; k++) {
              var a = alts[k];
              if (!shown(a) || norm(a.innerText) !== text) continue;
              var s = score(a);
              if (s > bestScore) { best = a; bestScore = s; n = 1; } else if (best && s === bestScore) { n++; }
            }
            return best && n === 1 ? best : null;
            """;

    static WebElement resolveInteractiveElement(WebElement healed, String actionType,
                                                        ElementFingerprint baseline,
                                                        String tierLabel, WebDriver driver) {
        if (healed == null) return null;
        healed = Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(healed, actionType, driver);
        if (InteractiveElements.isNativeSelectAction(actionType)) return resolveNativeSelect(healed, tierLabel);
        if ("isElementSelected".equals(actionType)) return resolveSelectableControl(healed, tierLabel, driver);
        if ("isElementEnabled".equals(actionType)) return resolveEnablableControl(healed, tierLabel, driver);
        boolean nonEditableTextAction = InteractiveElements.isTextInputAction(actionType)
                && baseline != null
                && !ElementFingerprint.isEditableControl(baseline.getTagName(), baseline.getType(), baseline.getRole());
        if (InteractiveElements.isTextInputAction(actionType) && !nonEditableTextAction) {
            return resolveTextInputElement(healed, actionType, tierLabel, driver);
        }
        if (!InteractiveElements.isClickLikeAction(actionType) && !nonEditableTextAction) {
            // only a TEXT read may move to the element that carries the text; an attribute or property read stays on the healed element
            // (a checkbox's "checked" or "value" must never be read from its label)
            if (actionType != null && (actionType.contains("Text") || actionType.contains("Read"))) {
                return resolveTextContainer(healed, tierLabel, driver);
            }
            return healed;
        }
        try {
            // Batch tag, role, computed cursor, ARIA interactive states, and classes in ONE JS round-trip
            String tag, role;
            boolean isPointer = false;
            boolean hasAriaInteractive = false;
            boolean hasExplicitEventOrTab = false;
            String cls = "";
            // first descendant per InteractiveElements.INNER_SELECTORS (same document-order match as findElement), read in the same script
            List<?> innerFirsts = null;

            try {
                Object raw = ((org.openqa.selenium.JavascriptExecutor) driver)
                        .executeScript("""
                            var e = arguments[0];
                            var s = window.getComputedStyle(e);
                            var isPtr = s ? (s.cursor === 'pointer') : false;
                            var r = e.getAttribute('role');
                            var ariaInt = e.hasAttribute('aria-expanded') || e.hasAttribute('aria-selected')
                                    || e.hasAttribute('aria-checked') || e.hasAttribute('aria-pressed')
                                    || e.hasAttribute('aria-haspopup');
                            var onclick = e.getAttribute('onclick');
                            var tab = e.getAttribute('tabindex');
                            var isTab = tab !== null && tab !== '-1';
                            var c = e.getAttribute('class');
                            var inner = [];
                            for (var i = 0; i < arguments[1].length; i++) inner.push(e.querySelector(arguments[1][i]));
                            return [e.tagName.toLowerCase(), r, isPtr, ariaInt, (onclick !== null && onclick !== '') || isTab, c || '', inner];
                        """, healed, List.of(InteractiveElements.INNER_SELECTORS));
                Object[] res = unpackJsArray(raw);
                if (res != null && res.length >= 6) {
                    tag = res[0] != null ? res[0].toString() : healed.getTagName().toLowerCase(java.util.Locale.ROOT);
                    role = res[1] != null ? res[1].toString() : null;
                    isPointer = Boolean.TRUE.equals(res[2]);
                    hasAriaInteractive = Boolean.TRUE.equals(res[3]);
                    hasExplicitEventOrTab = Boolean.TRUE.equals(res[4]);
                    cls = res[5] != null ? res[5].toString().toLowerCase(java.util.Locale.ROOT) : "";
                    if (res.length >= 7 && res[6] instanceof List<?> l && l.size() == InteractiveElements.INNER_SELECTORS.length) innerFirsts = l;
                } else {
                    tag = healed.getTagName().toLowerCase(java.util.Locale.ROOT);
                    role = healed.getAttribute("role");
                }
            } catch (Exception jse) {
                tag = healed.getTagName().toLowerCase(java.util.Locale.ROOT);
                role = healed.getAttribute("role");
            }

            if (InteractiveElements.TAGS.contains(tag)) return healed;

            if (role != null) {
                for (String r : role.toLowerCase(java.util.Locale.ROOT).trim().split("\\s+")) {
                    if (InteractiveElements.ROLES.contains(r)) return healed;
                }
            }

            // Custom elements (web components with hyphens) are valid interactive targets
            if (tag.contains("-")) {
                return healed;
            }

            // Elements explicitly styled with pointer cursor, ARIA interactive states, or explicit click/tabindex
            if (isPointer || hasAriaInteractive || hasExplicitEventOrTab) {
                return healed;
            }

            // Specific data/grid/table item classes (avoid generic layout wrappers like "row" or "card" unless specifically grid/table)
            boolean isDataGridClass = cls.contains("grid-row") || cls.contains("table-row")
                    || cls.contains("cell") || cls.contains("clickable") || cls.contains("btn")
                    || cls.contains("tab") || cls.contains("toggle") || cls.contains("chip");
            if (!cls.isEmpty() && isDataGridClass) {
                return healed;
            }

            for (int si = 0; si < InteractiveElements.INNER_SELECTORS.length; si++) {
                String selector = InteractiveElements.INNER_SELECTORS[si];
                try {
                    WebElement inner;
                    if (innerFirsts != null) {
                        if (!(innerFirsts.get(si) instanceof WebElement known)) continue;   // no such descendant
                        inner = known;
                    } else {
                        inner = healed.findElement(By.cssSelector(selector));
                    }
                    if (inner.isDisplayed()) {
                        Reporter.log("[" + tierLabel + "] Resolved container <" + tag
                                + "> → inner interactive <" + inner.getTagName() + ">", LogLevel.INFO_YELLOW);
                        return inner;
                    }
                } catch (NoSuchElementException ignored) {}
            }

            Reporter.log("[" + tierLabel + "] Healed element is container <" + tag
                    + "> with no interactive child for click action — skipping", LogLevel.WARN);
            return null;
        } catch (Exception ex) {
            return healed;
        }
    }

    private static final String SELECTABLE_JS = Ellithium.core.ai.internal.BrowserScripts.SELECTABLE_CONTROL_JS;

    /**
     * Selection-state query ({@code isElementSelected}): Selenium's isSelected() reports state only for native controls (option, checkbox,
     * radio) and is always false on ARIA widgets. A healed label resolves to its control, a wrapper to its single native control; anything
     * else is rejected instead of reporting a meaningless "not selected".
     */
    static WebElement resolveSelectableControl(WebElement healed, String tierLabel, WebDriver driver) {
        try {
            Object r = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(SELECTABLE_JS, healed);
            if (r instanceof WebElement w) return w;
            Reporter.log("[" + tierLabel + "] selection query: healed element is not a selectable control — rejected", LogLevel.DEBUG);
            return null;
        } catch (Exception e) {
            return healed;
        }
    }

    private static final String ENABLABLE_JS = Ellithium.core.ai.internal.BrowserScripts.ENABLABLE_CONTROL_JS;

    /**
     * Enabled-state query ({@code isElementEnabled}): only a control can be enabled or disabled (native form controls, interactive ARIA
     * roles, or an element exposing disabled / aria-disabled). A healed wrapper resolves to its single such control; anything else is
     * rejected instead of reporting the enabled state of a container.
     */
    static WebElement resolveEnablableControl(WebElement healed, String tierLabel, WebDriver driver) {
        try {
            Object r = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(ENABLABLE_JS, healed);
            if (r instanceof WebElement w) return w;
            Reporter.log("[" + tierLabel + "] enabled-state query: healed element is not a control — rejected", LogLevel.DEBUG);
            return null;
        } catch (Exception e) {
            return healed;
        }
    }

    private static WebElement resolveTextContainer(WebElement healed, String tierLabel, WebDriver driver) {
        try {
            String tag = healed.getTagName().toLowerCase(java.util.Locale.ROOT);
            if ("input".equals(tag) || "img".equals(tag) || "svg".equals(tag) || "hr".equals(tag)) {
                try {
                    List<WebElement> parents = healed.findElements(By.xpath("./ancestor::*[self::label or self::p or self::span or self::div][1]"));
                    if (!parents.isEmpty() && !parents.get(0).getText().isBlank()) {
                        return parents.get(0);
                    }
                } catch (Exception ignored) {}
            }
            String text = healed.getText();
            if (text != null && !text.isBlank()) {
                return healed;
            }
            try {
                List<WebElement> parents = healed.findElements(By.xpath("./ancestor::*[self::label or self::p or self::span or self::div or self::h1 or self::h2 or self::h3][1]"));
                if (!parents.isEmpty() && !parents.get(0).getText().isBlank()) {
                    return parents.get(0);
                }
            } catch (Exception ignored) {}
        } catch (Exception ignored) {}
        return healed;
    }

    private static final java.util.Set<String> NON_TEXT_INPUT_TYPES = java.util.Set.of(
            "hidden", "button", "submit", "checkbox", "radio", "image");

    private record TextAttributes(String tag, String role, String type, String contentEditable, boolean blocked) {
        TextAttributes(String tag, String role, String type, String contentEditable) { this(tag, role, type, contentEditable, false); }
    }

    /**
     * Dropdown actions use Selenium's {@code Select}, which accepts only a {@code <select>}: the healed element itself, or the single
     * {@code <select>} inside a healed container (a wrapper / label row). Anything else is rejected instead of being persisted as a
     * heal the action then fails on.
     */
    private static WebElement resolveNativeSelect(WebElement healed, String tierLabel) {
        try {
            if ("select".equalsIgnoreCase(healed.getTagName())) return healed;
            List<WebElement> inner = healed.findElements(By.tagName("select"));
            if (inner.size() == 1) return inner.get(0);
            Reporter.log("[" + tierLabel + "] dropdown action: healed <" + healed.getTagName() + "> is not a <select> and holds "
                    + inner.size() + " — rejected", LogLevel.DEBUG);
        } catch (Exception ignored) {}
        return null;
    }

    private static Object[] unpackJsArray(Object result) {
        if (result instanceof java.util.List<?> list) {
            return list.toArray();
        }
        if (result instanceof Object[] arr) {
            return arr;
        }
        return null;
    }

    private static TextAttributes extractTextAttributes(WebElement healed, WebDriver driver) {
        try {
            Object raw = ((org.openqa.selenium.JavascriptExecutor) driver)
                    .executeScript("var e=arguments[0]; return [e.tagName.toLowerCase(), e.getAttribute('role'), e.getAttribute('type'), e.getAttribute('contenteditable'),"
                            + " !!(e.readOnly || e.getAttribute('aria-readonly') === 'true')];", healed);
            Object[] res = unpackJsArray(raw);
            if (res != null && res.length >= 4) {
                return new TextAttributes(
                        res[0] != null ? res[0].toString() : healed.getTagName().toLowerCase(java.util.Locale.ROOT),
                        res[1] != null ? res[1].toString() : null,
                        res[2] != null ? res[2].toString() : null,
                        res[3] != null ? res[3].toString() : null,
                        res.length >= 5 && Boolean.TRUE.equals(res[4])
                );
            }
        } catch (Exception ignored) {}
        return new TextAttributes(
                healed.getTagName().toLowerCase(java.util.Locale.ROOT),
                healed.getAttribute("role"),
                healed.getAttribute("type"),
                healed.getAttribute("contenteditable")
        );
    }

    private static boolean isTextInputTarget(TextAttributes attrs) {
        boolean isInputTag = InteractiveElements.TEXT_INPUT_TAGS.contains(attrs.tag());
        boolean isNonTextType = attrs.type() != null && NON_TEXT_INPUT_TYPES.contains(attrs.type().toLowerCase(java.util.Locale.ROOT));
        boolean isEditable = "true".equalsIgnoreCase(attrs.contentEditable()) || "".equals(attrs.contentEditable());
        boolean isRoleText = false;
        if (attrs.role() != null) {
            for (String r : attrs.role().toLowerCase(java.util.Locale.ROOT).trim().split("\\s+")) {
                if (InteractiveElements.TEXT_INPUT_ROLES.contains(r)) {
                    isRoleText = true;
                    break;
                }
            }
        }
        return (isInputTag && !isNonTextType) || isEditable || isRoleText;
    }

    private static WebElement findInnerEditable(WebElement healed, String tag, String tierLabel) {
        for (String selector : InteractiveElements.INNER_TEXT_SELECTORS) {
            try {
                WebElement inner = healed.findElement(By.cssSelector(selector));
                if (inner.isDisplayed() && inner.isEnabled()) {
                    Reporter.log("[" + tierLabel + "] Resolved container <" + tag
                            + "> → inner editable <" + inner.getTagName() + ">", LogLevel.INFO_YELLOW);
                    return inner;
                }
            } catch (NoSuchElementException ignored) {}
        }
        Reporter.log("[" + tierLabel + "] Healed element is container <" + tag
                + "> with no editable child for text input action — skipping", LogLevel.WARN);
        return null;
    }

    private static WebElement resolveTextInputElement(WebElement healed, String actionType,
                                                      String tierLabel, WebDriver driver) {
        try {
            TextAttributes attrs = extractTextAttributes(healed, driver);
            if (attrs.blocked()) {
                // a read-only field or cell never takes text (a disabled one may be enabled moments later, so it is kept)
                Reporter.log("[" + tierLabel + "] text action: healed <" + attrs.tag() + "> is read-only — rejected", LogLevel.DEBUG);
                return null;
            }
            if (isTextInputTarget(attrs)) {
                return healed;
            }
            return findInnerEditable(healed, attrs.tag(), tierLabel);
        } catch (Exception ex) {
            try {
                String tag = healed.getTagName().toLowerCase(java.util.Locale.ROOT);
                String role = healed.getAttribute("role");
                if (InteractiveElements.TEXT_INPUT_TAGS.contains(tag)) return healed;
                if (role != null) {
                    for (String r : role.toLowerCase(java.util.Locale.ROOT).trim().split("\\s+")) {
                        if (InteractiveElements.TEXT_INPUT_ROLES.contains(r)) return healed;
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }
    }

    /**
     * Reconstructs the strongest DOM-validated locator for a healed element via
     * {@link HealedLocatorBuilder}; falls back to the lightweight fingerprint reconstruction.
     */
    private static By reconstructBest(WebDriver driver, WebElement healed,
                                      ElementFingerprint baseline) {
        By best = HealedLocatorBuilder.build(driver, healed, baseline);
        return best != null ? best : ElementFingerprint.reconstructLocator(healed);
    }

    private static WebElement guardStaleHeal(WebDriver driver, WebElement healed,
                                             ElementFingerprint baseline, By fallback) {
        if (healed == null) return null;
        try {
            healed.isEnabled();
            return healed;
        } catch (org.openqa.selenium.StaleElementReferenceException stale) {
            if (fallback != null) {
                try {
                    List<WebElement> candidates = driver.findElements(fallback);
                    if (candidates.size() == 1) {
                        Reporter.log("Healed element went stale — re-resolved uniquely via "
                                + fallback, LogLevel.INFO_YELLOW);
                        return candidates.get(0);
                    }
                    if (!candidates.isEmpty()) {
                        // Multiple matches: pick the best-scoring candidate against the baseline.
                        // No threshold gate here — this is stale recovery, not a fresh heal;
                        // the locator was already validated. Any re-found element is better than stale.
                        if (baseline != null) {
                            WebElement best = null;
                            double bestScore = -1;
                            for (WebElement c : candidates) {
                                try {
                                    double s = baseline.scoreSimilarity(c);
                                    if (s > bestScore) { bestScore = s; best = c; }
                                } catch (Exception ignored) {}
                            }
                            if (best != null) {
                                Reporter.log("Healed element went stale — re-resolved via fingerprint score "
                                        + String.format("%.2f", bestScore) + " using " + fallback,
                                        LogLevel.INFO_YELLOW);
                                return best;
                            }
                        }
                        return candidates.get(0);
                    }
                } catch (Exception ignored) {}
            }
            return null;
        } catch (Exception other) {
            return healed;
        }
    }
}

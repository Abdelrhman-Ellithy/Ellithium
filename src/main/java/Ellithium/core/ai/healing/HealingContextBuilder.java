package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.LLMProvider;
import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.dom.ExecutionTraceBuffer;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.ai.sanitizers.DOMMinimizer;
import Ellithium.core.ai.sanitizers.DataScrubber;
import Ellithium.core.ai.scoring.SemanticQueryBuilder;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import io.appium.java_client.AppiumDriver;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class HealingContextBuilder {

    /**
     * Tier-3 work (DOM / accessibility / screenshot parts, the LLM retry chain) runs on its own virtual thread. Virtual threads never keep
     * the JVM alive, so there is no pool to shut down and nothing ever rejects a task: the former shared executor could be shut down by
     * the suite-end cleanup while another thread was submitting (RejectedExecutionException in that heal). Running workers are tracked
     * only so the suite end can interrupt them, boundedly.
     */
    private static final java.util.concurrent.ThreadFactory TIER3_THREADS = Thread.ofVirtual().name("ellithium-tier3-", 0).factory();
    private static final java.util.Set<Thread> TIER3_ACTIVE = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.Executor TIER3_EXECUTOR = task -> {
        Thread worker = TIER3_THREADS.newThread(() -> {
            TIER3_ACTIVE.add(Thread.currentThread());
            try {
                task.run();
            } finally {
                TIER3_ACTIVE.remove(Thread.currentThread());
            }
        });
        worker.start();
    };

    // A context part that is not ready in time is left out (the LLM heals with less context) instead of holding the heal:
    // each part is a script / screenshot on the page, and a hung page used to block for the WebDriver script timeout.
    private static final long CONTEXT_PART_MAX_MS = 10_000L;
    // Tier-3 prompt budget: accessibility tree, minimised HTML (candidate regions first, then the page) and one candidate region
    private static final int TIER3_AX_MAX_CHARS = 8_000;
    private static final int TIER3_DOM_MAX_CHARS = 15_000;
    private static final int TIER3_REGION_MAX_CHARS = 800;
    private static final long SCREENSHOT_MAX_MS = 5_000L;

    /** The part's value, waiting at most {@code capMs} and never past this heal's deadline; cancelled on timeout. */
    private static <T> T boundedGet(java.util.concurrent.CompletableFuture<T> part, long capMs) throws Exception {
        long waitMs = Math.min(capMs, Math.max(0L, Ellithium.core.ai.context.HealingContext.currentRemainingMillis()));
        try {
            return part.get(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            part.cancel(true);
            throw new java.util.concurrent.TimeoutException("not ready within " + waitMs + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            part.cancel(true);
            throw e;
        }
    }

    /** The executor for Tier-3 work: one virtual thread per task, never shut down, never rejecting. */
    static java.util.concurrent.Executor tier3PrepPool() {
        return TIER3_EXECUTOR;
    }

    /** Suite end: interrupts the Tier-3 work still running and waits at most 2 s for it (later work is still accepted). */
    static int shutdownTier3Pool() {
        return interruptTier3Work(2_000L);
    }

    /** Interrupts every running Tier-3 worker and waits at most {@code maxWaitMs} for them; returns how many were still running then. */
    static int interruptTier3Work(long maxWaitMs) {
        java.util.List<Thread> running = new java.util.ArrayList<>(TIER3_ACTIVE);
        for (Thread t : running) t.interrupt();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(0L, maxWaitMs));
        for (Thread t : running) {
            long left = deadline - System.nanoTime();
            if (left <= 0) break;
            try {
                t.join(java.time.Duration.ofNanos(left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        int alive = 0;
        for (Thread t : running) if (t.isAlive()) alive++;
        return alive;
    }

    /** Test hook: Tier-3 workers running now. */
    static int activeTier3Workers() {
        return TIER3_ACTIVE.size();
    }

    static class HealingContext {
        String brokenLocatorStr;
        String byMethod;
        String byValue;
        String pageClassName;
        String methodName;
        String actionType;
        String callSiteSource;
        String minimizedDom;
        /** Accessibility tree (browser JS, or the pruned native hierarchy in an Appium native context); "" when unavailable */
        String axTree;
        String executionTrace;
        String filePath;
        String fieldName;
        int lineNumber;
        boolean isMobile;
        byte[] screenshot;
        ElementFingerprint baseline;
        String semanticQuery;
    }

    static class SourceLocation {
        final String filePath;
        final String fieldName;
        final String className;
        final String methodName;
        final int lineNumber;

        SourceLocation(String filePath, String fieldName, String className, String methodName, int lineNumber) {
            this.filePath = filePath;
            this.fieldName = fieldName;
            this.className = className;
            this.methodName = methodName;
            this.lineNumber = lineNumber;
        }
    }

    static HealingContext build(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace,
                                LLMProvider provider, HealingStrategy strategy) {
        return build(driver, brokenLocator, stackTrace, provider, strategy, null);
    }

    static HealingContext build(WebDriver driver, By brokenLocator, StackTraceElement[] stackTrace,
                                LLMProvider provider, HealingStrategy strategy, HealingHints hints) {
        HealingContext ctx = new HealingContext();
        ctx.brokenLocatorStr = brokenLocator.toString();
        ctx.isMobile = driver instanceof AppiumDriver;

        parseByLocator(brokenLocator.toString(), ctx);

        SourceLocation srcLoc = resolveSourceLocation(stackTrace);
        if (srcLoc != null) {
            ctx.pageClassName = srcLoc.className;
            ctx.methodName = srcLoc.methodName;
            ctx.filePath = srcLoc.filePath;
            ctx.fieldName = srcLoc.fieldName;
            ctx.lineNumber = srcLoc.lineNumber;
        }

        ctx.actionType = extractActionType(stackTrace);

        if (ctx.filePath != null && ctx.lineNumber > 0) {
            ctx.callSiteSource = readCallSiteSource(ctx.filePath, ctx.lineNumber);
        }

        ctx.baseline = BaselineStore.getBaseline(driver, brokenLocator);

        ctx.semanticQuery = SemanticQueryBuilder.buildFromContext(
                ctx.actionType, ctx.brokenLocatorStr, ctx.methodName, ctx.baseline);

        boolean visionAllowedHere = ctx.isMobile
                ? AIConfigLoader.isVisionAllowedOnMobile()
                : AIConfigLoader.isVisionAllowedOnWeb();
        boolean wantScreenshot = provider != null
                && provider.supportsVision()
                && strategy != HealingStrategy.SUGGEST_ONLY
                && visionAllowedHere
                && driver instanceof org.openqa.selenium.TakesScreenshot;
        if (provider != null && provider.supportsVision() && !visionAllowedHere) {
            String flag = ctx.isMobile ? "ai.vision.allowMobile" : "ai.vision.allowWeb";
            Reporter.log("AI Self-Healing: screenshot withheld from LLM (" + flag + "=false) "
                    + "— set it true to enable visual healing (PII consideration)", LogLevel.DEBUG);
        }

        java.util.concurrent.CompletableFuture<String> domF;
        if (strategy == HealingStrategy.SUGGEST_ONLY) {
            domF = java.util.concurrent.CompletableFuture.completedFuture("");
        } else {
            // Minimized HTML (the native hierarchy of an Appium native context is carried by the accessibility tree instead)
            domF = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                Ellithium.core.execution.listener.seleniumListener.suppressLogging();
                try {
                    if (Ellithium.core.ai.sanitizers.AccessibilityTreeExtractor.isNativeAppContext(driver)) return "";
                    String source = driver.getPageSource();
                    int domMax = TIER3_DOM_MAX_CHARS;
                    if (hints != null
                            && !hints.getTier2TopCandidates().isEmpty()) {
                        java.util.List<DOMMinimizer.Region> regions = Ellithium.core.ai.sanitizers.CandidateRegions.extract(driver, hints);
                        if (!regions.isEmpty()) {
                            return DOMMinimizer.packCandidateFirst(regions, source, domMax, TIER3_REGION_MAX_CHARS);
                        }
                    }
                    return DOMMinimizer.minimize(source, domMax);
                } catch (Exception e) {
                    return "";
                } finally {
                    Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                }
            }, tier3PrepPool());
        }
        java.util.concurrent.CompletableFuture<String> axF = (strategy == HealingStrategy.SUGGEST_ONLY)
                ? java.util.concurrent.CompletableFuture.completedFuture("")
                : java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    Ellithium.core.execution.listener.seleniumListener.suppressLogging();
                    try {
                        return Ellithium.core.ai.sanitizers.AccessibilityTreeExtractor.extractForTier3(driver, hints,
                                TIER3_AX_MAX_CHARS);
                    } finally {
                        Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                    }
                }, tier3PrepPool());
        java.util.concurrent.CompletableFuture<byte[]> shotF = wantScreenshot
                ? java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
                        try {
                            return ((org.openqa.selenium.TakesScreenshot) driver)
                                    .getScreenshotAs(org.openqa.selenium.OutputType.BYTES);
                        } catch (Exception e) {
                            Reporter.log("Failed to capture screenshot for visual healing: "
                                    + e.getMessage(), LogLevel.WARN);
                            return null;
                        } finally {
                            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                        }
                    }, tier3PrepPool())
                : java.util.concurrent.CompletableFuture.completedFuture(null);

        try {
            ctx.minimizedDom = DataScrubber.scrub(boundedGet(domF, CONTEXT_PART_MAX_MS));
        } catch (Exception e) {
            ctx.minimizedDom = "";
            Reporter.log("AI Self-Healing: DOM minimization failed — LLM will heal without DOM context: "
                    + e.getMessage(), LogLevel.WARN);
        }
        try {
            ctx.axTree = DataScrubber.scrub(boundedGet(axF, CONTEXT_PART_MAX_MS));
        } catch (Exception e) {
            ctx.axTree = "";
        }
        ctx.executionTrace = AIConfigLoader.isTier3ExecutionTraceIncluded()
                ? ExecutionTraceBuffer.formatForPrompt()
                : "";
        try {
            ctx.screenshot = boundedGet(shotF, SCREENSHOT_MAX_MS);
            if (ctx.screenshot != null) {
                Reporter.log("[TIER 3] screenshot captured for visual context", LogLevel.DEBUG);
            }
        } catch (Exception ignored) {}

        return ctx;
    }

    // compiled once (parseByLocator runs for every queued source patch and Tier-3 context; the field search per heal)
    private static final Pattern BY_LOCATOR = Pattern.compile("(?:By|AppiumBy)\\.([a-zA-Z]+):\\s*(.*)");
    private static final Pattern CALL_LINE_IDENTIFIER = Pattern.compile("(?:this\\.)?([a-zA-Z_][a-zA-Z0-9_]*)");
    private static final Pattern BY_FIELD_DECLARATION = Pattern.compile("(?:private|protected|public)?\\s*(?:static\\s+)?(?:final\\s+)?By\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*(?:=|;)");

    static void parseByLocator(String locatorStr, HealingContext ctx) {
        if (locatorStr == null) return;
        Matcher m = BY_LOCATOR.matcher(locatorStr);
        if (m.find()) {
            ctx.byMethod = m.group(1);
            ctx.byValue = m.group(2).trim();
        }
    }

    static String extractActionType(StackTraceElement[] stackTrace) {
        return Ellithium.core.ai.dom.ActionStackResolver.extractAction(stackTrace);
    }

    static String readCallSiteSource(String filePath, int lineNumber) {
        try {
            if (filePath == null || lineNumber < 1) return null;
            List<String> lines = java.nio.file.Files.readAllLines(java.nio.file.Paths.get(filePath));
            int start = Math.max(0, lineNumber - 3);
            int end = Math.min(lines.size(), lineNumber + 2);
            StringBuilder sb = new StringBuilder();
            for (int i = start; i < end; i++) {
                sb.append(lines.get(i)).append("\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    static SourceLocation resolveSourceLocation(StackTraceElement[] stackTrace) {
        if (stackTrace == null || stackTrace.length == 0) return null;
        for (StackTraceElement frame : stackTrace) {
            if (!isFrameworkFrame(frame.getClassName())) {
                return resolveLocationForFrame(frame);
            }
        }
        return null;
    }

    private static boolean isFrameworkFrame(String className) {
        return className.startsWith("Ellithium.")
                || className.startsWith("org.openqa.selenium")
                || className.startsWith("java.")
                || className.startsWith("sun.")
                || className.startsWith("io.cucumber")
                || className.startsWith("io.qameta")
                || className.startsWith("org.testng")
                || className.startsWith("net.bytebuddy");
    }

    private static SourceLocation resolveLocationForFrame(StackTraceElement frame) {
        String className = frame.getClassName();
        String sourceClassName = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
        String classFilePart = sourceClassName.replace('.', '/') + ".java";
        String resolvedPath = null;
        for (String root : new String[]{"src/test/java/", "src/main/java/"}) {
            String candidate = root + classFilePart;
            if (new java.io.File(candidate).exists()) {
                resolvedPath = candidate;
                break;
            }
        }
        int callSiteLine = frame.getLineNumber();

        if (resolvedPath == null) {
            return new SourceLocation(null, null, className, frame.getMethodName(), callSiteLine);
        }

        String fieldName = resolveFieldNameFromSource(resolvedPath, callSiteLine);

        Reporter.log("[HEALING] source located: " + resolvedPath + ":" + callSiteLine
                + (fieldName != null ? " field='" + fieldName + "'" : ""), LogLevel.DEBUG);
        return new SourceLocation(resolvedPath, fieldName, className, frame.getMethodName(), callSiteLine);
    }

    /** Field names per (file, line, size, mtime): a heal resolves the same call site 2-4 times; the file is read once. */
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<String>> FIELD_NAME_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int FIELD_NAME_CACHE_MAX = 4_096;

    static String resolveFieldNameFromSource(String filePath, int callSiteLine) {
        if (filePath == null) return null;
        java.io.File file = new java.io.File(filePath);
        String key = filePath + "|" + callSiteLine + "|" + file.length() + "|" + file.lastModified();
        java.util.Optional<String> cached = FIELD_NAME_CACHE.get(key);
        if (cached != null) return cached.orElse(null);
        String fieldName = computeFieldNameFromSource(filePath, callSiteLine);
        if (FIELD_NAME_CACHE.size() >= FIELD_NAME_CACHE_MAX) FIELD_NAME_CACHE.clear();
        FIELD_NAME_CACHE.put(key, java.util.Optional.ofNullable(fieldName));
        return fieldName;
    }

    private static String computeFieldNameFromSource(String filePath, int callSiteLine) {
        try {
            if (filePath == null) return null;
            List<String> lines = java.nio.file.Files.readAllLines(java.nio.file.Paths.get(filePath));
            if (callSiteLine < 1 || callSiteLine > lines.size()) return null;

            String callLine = lines.get(callSiteLine - 1).trim();

            // If the call-site specifies an inline locator directly (e.g. By.id("...") or AppiumBy.xpath("...")),
            // there is no field to patch — inline call-site patching should be used instead.
            if (callLine.matches(".*(?:By|AppiumBy)\\.[a-zA-Z]+\\(.*")) {
                return null;
            }

            java.util.regex.Matcher m = CALL_LINE_IDENTIFIER.matcher(callLine);
            java.util.List<String> candidates = new java.util.ArrayList<>();
            while (m.find()) candidates.add(m.group(1));

            Pattern fieldPattern = BY_FIELD_DECLARATION;

            // First search upwards from call site (most common place for fields in Page Objects)
            for (int i = callSiteLine - 2; i >= 0; i--) {
                String srcLine = lines.get(i).trim();
                java.util.regex.Matcher fieldMatcher = fieldPattern.matcher(srcLine);
                if (fieldMatcher.find()) {
                    String foundField = fieldMatcher.group(1);
                    if (candidates.contains(foundField)) {
                        return foundField;
                    }
                }
            }

            // Also search downwards in case fields are declared below methods
            for (int i = callSiteLine; i < lines.size(); i++) {
                String srcLine = lines.get(i).trim();
                java.util.regex.Matcher fieldMatcher = fieldPattern.matcher(srcLine);
                if (fieldMatcher.find()) {
                    String foundField = fieldMatcher.group(1);
                    if (candidates.contains(foundField)) {
                        return foundField;
                    }
                }
            }
        } catch (Exception e) {
            Reporter.log("AI Healer: Could not read source for field resolution: " + e.getMessage(), LogLevel.WARN);
        }
        return null;
    }
}

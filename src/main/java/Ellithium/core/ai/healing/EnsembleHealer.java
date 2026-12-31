package Ellithium.core.ai.healing;

import Ellithium.core.ai.DriverProfile;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.ai.scoring.ElementVectorCache;
import Ellithium.core.ai.scoring.SemanticNameExtractor;
import Ellithium.core.ai.scoring.SemanticQueryBuilder;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Tier 2 local embedding healer. */
public class EnsembleHealer {

    private static final String EXTERNAL_MODEL_DIR = System.getProperty("ellithium.ai.modelDir",
            System.getProperty("user.home") + "/.ellithium/ai-model");
    /**
     * Task-specific query prefix, applied to queries only (never documents). MUST stay
     * byte-identical to {@code BGE_QUERY_PREFIX} in {@code finetune/01_data_generation.py} and
     * {@code finetune/02_finetune.py} — the model is fine-tuned with this exact prefix, so this
     * constant and the retrained ONNX model must always ship together.
     */
    private static final String BGE_QUERY_PREFIX   =
            "Locate this UI element: ";
    private static final int MAX_SEQ_LEN      = 128;
    private static final int MAX_TEXT_CHARS   = 240;
    private static final int MAX_CLASS_TOKENS = 6;
    private static final int MAX_HREF_TOKENS  = 5;
    private static final double EARLY_EXIT_COMBINED          = 0.95;
    private static final double COSINE_CORROBORATION_FLOOR   = 0.55;

    private static volatile boolean initialized = false;
    private static volatile boolean available   = false;
    private static final java.util.concurrent.atomic.AtomicInteger EMBED_IN_FLIGHT =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static Object ortEnvironment = null;
    private static Object tokenizer      = null;

    // ORT session pool. Auto-computes from heap/CPU unless -Dellithium.ai.onnxSessionPoolSize=N is set.
    // Each session ~34 MB native heap. Memory bound prevents OOM on constrained CI agents.
    //
    // Keep -Dsurefire.threadCount <= SESSION_POOL_SIZE (default cap 8): a full-scan Tier-2 fallback
    // does up to ai.onnx.maxCandidates sequential embed() calls, each a session-pool acquire with a
    // bounded wait — exceeding the pool size with more parallel test threads compounds those waits
    // across threads. Raise -Dellithium.ai.onnxSessionPoolSize to match higher parallelism.
    private static final int SESSION_POOL_SIZE = resolveSessionPoolSize();

    private static int resolveSessionPoolSize() {
        int prop = Integer.getInteger("ellithium.ai.onnxSessionPoolSize", -1);
        if (prop > 0) return prop;
        long maxHeap = Runtime.getRuntime().maxMemory();
        int memBound = (int) Math.max(1, maxHeap / (34L * 1024 * 1024));
        return Math.min(Runtime.getRuntime().availableProcessors(), Math.min(memBound, 8));
    }
    private static final java.util.concurrent.LinkedBlockingQueue<Object> SESSION_POOL =
            new java.util.concurrent.LinkedBlockingQueue<>(SESSION_POOL_SIZE);

    private static final long SESSION_ACQUIRE_TIMEOUT_MS =
            Long.getLong("ellithium.ai.onnxSessionAcquireMs", 8_000L);

    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_BATCH_CALLERS =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<float[]>>
            IN_FLIGHT_EMBEDS = new java.util.concurrent.ConcurrentHashMap<>();

    // ONNX inference is CPU-bound — it MUST run on bounded platform threads, never virtual threads
    // or the shared common ForkJoinPool. Sized to SESSION_POOL_SIZE so the offloaded query-embed
    // never contends for more sessions than exist.
    private static final java.util.concurrent.ExecutorService EMBED_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(SESSION_POOL_SIZE,
                    Thread.ofPlatform().daemon(true).name("ellithium-onnx-embed", 0).factory());

    private static volatile java.util.concurrent.CompletableFuture<Void> INIT_FUTURE;

    public static synchronized void initializeAsync() {
        if (INIT_FUTURE != null || initialized) return;
        java.util.concurrent.CompletableFuture<Void> f = new java.util.concurrent.CompletableFuture<>();
        INIT_FUTURE = f;
        Thread.ofPlatform().daemon(true).name("ellithium-onnx-init").start(() -> {
            try { initialize(); } finally { f.complete(null); }
        });
    }

    static void awaitInit() {
        java.util.concurrent.CompletableFuture<Void> f = INIT_FUTURE;
        if (f == null && !initialized) {
            Reporter.log("[LOCAL AI MODEL] awaitInit called before initializeAsync — starting init now "
                    + "(ensure GeneralHandler.StartRoutine() is invoked before healing)", LogLevel.DEBUG);
            initializeAsync();
            f = INIT_FUTURE;
        }
        if (f != null && !f.isDone()) {
            try {
                f.get(AIConfigLoader.getOnnxInitMaxWaitMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {}
        }
    }

    private static Method mEncode, mGetIds, mGetMask, mGetTypes, mCreateTensor, mSessionRun, mOnnxGetValue;

    /**
     * Loads the ONNX model and tokenizer from JAR resources.
     * Called by GeneralHandler at suite startup. Safe to call multiple times.
     */
    public static synchronized void initialize() {
        if (initialized) return;
        initialized = true;

        // The model takes the longest to decrypt, so the tokenizer and the ranking files are loaded at the same time.
        final java.util.concurrent.FutureTask<Boolean> tokenizerTask = new java.util.concurrent.FutureTask<>(() -> {
            byte[] tokenizerBytes = tokenizerBytes();
            if (tokenizerBytes == null) return false;
            initTokenizer(tokenizerBytes);
            return true;
        });
        if (Ellithium.core.ai.crypto.ModelDecryptor.isModelResourcePresent()) {
            Thread.ofPlatform().daemon(true).name("ellithium-tokenizer-init").start(() -> {
                tokenizerTask.run();
                TreeFusion.available();
                BayesGate.minPool();
            });
        }

        byte[] modelBytes = Ellithium.core.ai.crypto.ModelDecryptor.decryptModel();
        if (modelBytes == null) {
            Reporter.log("[LOCAL AI MODEL] Model not found — Tier 2 unavailable", LogLevel.WARN);
            return;
        }

        try {
            initOrtSession(modelBytes);
            if (!loaded(tokenizerTask)) {
                Reporter.log("[LOCAL AI MODEL] Tokenizer not found — Tier 2 unavailable", LogLevel.WARN);
                return;
            }
            available = true;
            // Warmup inference: forces ORT JIT compilation so the first real heal
            // doesn't pay a 2-5× latency penalty. It runs before the pool grows, so it has the cores for itself.
            try { embed("warmup click button input", false); } catch (Exception ignored) {}
            Reporter.log("[LOCAL AI MODEL] Tier 2 ready", LogLevel.INFO_GREEN);

            // Create SESSION_POOL_SIZE-1 additional sessions on a daemon thread so the pool
            // reaches its configured depth without blocking suite startup.
            final int extraSessions = SESSION_POOL_SIZE - 1;
            if (extraSessions > 0) {
                // ONE copy of modelBytes serves every extra session (createSession only reads it); it is zeroed once the
                // pool is built or expansion stops (was one full copy per extra session held at the same time)
                final byte[] copy = java.util.Arrays.copyOf(modelBytes, modelBytes.length);
                java.util.Arrays.fill(modelBytes, (byte) 0);
                Thread.ofPlatform().daemon(true).name("ellithium-onnx-pool-expand").start(() -> {
                  try {
                    for (int i = 0; i < extraSessions; i++) {
                        try {
                            Object envRef = ortEnvironment;
                            if (!initialized || envRef == null) {
                                break;
                            }
                            Class<?> optClass2 = Class.forName("ai.onnxruntime.OrtSession$SessionOptions");
                            Object opts2 = optClass2.getDeclaredConstructor().newInstance();
                            capOrtThreads(optClass2, opts2);
                            Object sess2;
                            try {
                                sess2 = envRef.getClass()
                                        .getMethod("createSession", byte[].class, optClass2)
                                        .invoke(envRef, copy, opts2);
                            } finally {
                                closeQuietly(opts2);   // native options handle: not needed once the session exists
                            }
                            // offered under the shutdown lock, and only to the environment it was made for: a session created while
                            // shutdown() drained the pool would otherwise sit in the static pool, bound to a closed environment
                            boolean kept;
                            synchronized (EnsembleHealer.class) {
                                kept = initialized && ortEnvironment == envRef && SESSION_POOL.offer(sess2);
                            }
                            if (!kept) {
                                closeQuietly(sess2);
                                break;
                            }
                        } catch (Throwable t) {
                            Reporter.log("[LOCAL AI MODEL] Extra ORT session " + (i + 2) + " failed — pool running at "
                                    + SESSION_POOL.size() + "/" + SESSION_POOL_SIZE + ": "
                                    + t.getClass().getSimpleName(), LogLevel.WARN);
                        }
                    }
                  } finally {
                    java.util.Arrays.fill(copy, (byte) 0);
                  }
                });
            } else {
                java.util.Arrays.fill(modelBytes, (byte) 0);
            }

        } catch (ClassNotFoundException e) {
            Reporter.log("[LOCAL AI MODEL] Required JARs not on classpath (onnxruntime / djl-tokenizers): "
                    + e.getMessage() + " — Tier 2 unavailable", LogLevel.WARN);
        } catch (Exception e) {
            Reporter.log("[LOCAL AI MODEL] Init failed: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + " — Tier 2 unavailable", LogLevel.WARN);
        } catch (Throwable t) {
            Reporter.log("[LOCAL AI MODEL] Init failed (native/JVM error): " + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + " — Tier 2 unavailable", LogLevel.WARN);
        }
    }

    private static byte[] tokenizerBytes() {
        byte[] bytes = Ellithium.core.ai.crypto.ModelDecryptor.loadTokenizer();
        if (bytes == null) {
            try (java.io.InputStream is = new java.io.FileInputStream(EXTERNAL_MODEL_DIR + "/tokenizer.json")) {
                bytes = readAllBytes(is);
            } catch (Exception ignored) {}
        }
        return bytes;
    }

    /** Waits for the tokenizer and passes its own error on, not the wrapper around it. */
    private static boolean loaded(java.util.concurrent.FutureTask<Boolean> task) throws Throwable {
        try {
            return task.get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause();
        }
    }

    /**
     * Closes the ORT session and releases native memory.
     * Called by GeneralHandler / CustomTestNGListener at suite teardown.
     */
    public static synchronized void shutdown() {
        available = false;
        // Drain in-flight embeds before closing the ORT session (max 5 s) to prevent
        // a native crash when shutdown races a concurrent heal on another thread.
        long deadline = System.currentTimeMillis() + 5_000;
        while (EMBED_IN_FLIGHT.get() > 0 && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        int stillInFlight = EMBED_IN_FLIGHT.get();
        if (stillInFlight > 0) {
            Reporter.log("[LOCAL AI MODEL] Closing ORT session with " + stillInFlight
                    + " embed call(s) still in flight after the 5s drain deadline — "
                    + "a concurrent inference may fail or crash the native runtime", LogLevel.WARN);
        }
        Object sess;
        while ((sess = SESSION_POOL.poll()) != null) closeQuietly(sess);
        closeQuietly(ortEnvironment);
        ortEnvironment = null;
        tokenizer      = null;
        initialized    = false;
        INIT_FUTURE    = null;
        IN_FLIGHT_EMBEDS.clear();
        Reporter.log("[LOCAL AI MODEL] ONNX session closed", LogLevel.DEBUG);
    }

    public static boolean isAvailable() {
        awaitInit();
        return available;
    }

    public static boolean isModelPresent() {
        if (Ellithium.core.ai.crypto.ModelDecryptor.isModelResourcePresent()) return true;
        return java.nio.file.Files.exists(
                java.nio.file.Paths.get(EXTERNAL_MODEL_DIR, "model_quantized.onnx.enc"));
    }

    /**
     * Ranks {@code candidates} by semantic similarity to {@code query} using the SAME technique as
     * Tier 2 healing: the ONNX embedding cosine when the local model is available, falling back to
     * deCamelCase token-Jaccard otherwise. Returns the most similar candidate, or {@code null} when
     * none has any semantic overlap. Reused (not duplicated) by multi-element set-healing to choose
     * which of a healed element's classes is the renamed shared set selector.
     */
    public static String mostSemanticallySimilar(String query, java.util.List<String> candidates) {
        if (query == null || query.isBlank() || candidates == null || candidates.isEmpty()) return null;
        if (isAvailable()) {
            float[] q = embed(query, true);
            if (q != null) {
                String best = null;
                double bestCos = Double.NEGATIVE_INFINITY;
                for (String c : candidates) {
                    if (c == null || c.isBlank()) continue;
                    float[] v = embed(c, false);
                    if (v == null) continue;
                    double cos = cosineSimilarity(q, v);
                    if (cos > bestCos) { bestCos = cos; best = c; }
                }
                if (best != null) return best;
            }
        }
        java.util.Set<String> queryTokens = deCamelTokens(query);
        String best = null;
        double bestJaccard = 0.0;
        for (String c : candidates) {
            if (c == null || c.isBlank()) continue;
            double j = jaccardTokens(queryTokens, deCamelTokens(c));
            if (j > bestJaccard) { bestJaccard = j; best = c; }
        }
        return best;
    }

    private static java.util.Set<String> deCamelTokens(String s) {
        java.util.Set<String> set = new java.util.HashSet<>();
        for (String t : SemanticQueryBuilder.deCamelCase(s).split("\\s+")) {
            if (!t.isBlank()) set.add(t);
        }
        return set;
    }

    private static double jaccardTokens(java.util.Set<String> a, java.util.Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = 0;
        for (String t : a) if (b.contains(t)) inter++;
        int union = a.size() + b.size() - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    /**
     * Attempts to heal a broken locator using local ONNX embedding similarity search.
     * Returns null immediately when unavailable (silent no-op in the cascade).
     */
    public static HealOutcome tryEnsembleHeal(WebDriver driver, By locator,
                                               String actionType, String callerMethod,
                                               String fieldName, String locatorValue,
                                               ElementFingerprint baseline) {
        return tryEnsembleHeal(driver, locator, actionType, callerMethod, fieldName,
                locatorValue, baseline, null);
    }

    /**
     * As the 7-arg overload, additionally consuming the cross-tier candidate shortlist collected by
     * Tier 1 ({@code hints}, may be null/empty). A non-empty shortlist is scored FIRST as a fast
     * path: a relative cosine comparison between 2–3 finalists Tier 1 already narrowed to (K embeds
     * instead of a page scan). A clear winner (margin ≥ {@link #SHORTLIST_MARGIN_MIN}) or a
     * corroborated single finalist heals immediately; anything indecisive — finalists too close or
     * all below the cosine floor — falls through to the full DOM scan, which decides with the
     * richer fused signals (strategy weight f2, baseline proximity f1) and its own soft margin gate.
     */
    public static HealOutcome tryEnsembleHeal(WebDriver driver, By locator,
                                               String actionType, String callerMethod,
                                               String fieldName, String locatorValue,
                                               ElementFingerprint baseline,
                                               Ellithium.core.ai.models.HealingHints hints) {
        awaitInit();
        if (!available) return null;

        boolean switchedFrame = (baseline != null) && baseline.enterIframeContext(driver);
        if (switchedFrame) {
            Reporter.log("[TIER 2] iframe context switched", LogLevel.DEBUG);
        }
        try {
            // cold start: the query is built from the parsed locator intent and call-site context (no CSS / XPath syntax, no noise words)
            String[] q = queryAndEmbedText(locator, actionType, locatorValue, callerMethod, baseline);
            String query = q[0];
            if (query.isBlank()) return null;
            final String embedText = q[1];

            // Overlap query embedding (ONNX, ~20ms) with DOM candidate collection (WebDriver, ~30ms).
            // DOM calls stay on this thread; embed runs on a pool thread — no WebDriver sharing.
            java.util.concurrent.CompletableFuture<float[]> queryFuture =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> embed(embedText, true), EMBED_POOL);

            if (baseline == null) {
                // cold start: ONE cold gate decides every heal. The word-matching pool is ranked alone when it exists (adding the page scan
                // to it was measured: same accuracy, +1.2 s per heal); without one, the page-scan candidates are ranked by the same gate
                // (the raw caller method never generates candidates or strategy names here)
                boolean wordPool = hints != null && hints.isFromV8Pool() && !hints.isEmpty();
                Map<WebElement, Double> scan = Map.of();
                if (!wordPool) {
                    Ellithium.core.execution.listener.seleniumListener.suppressLogging();
                    try {
                        scan = coldScanCandidates(driver, actionType, fieldName, locatorValue);
                    } finally {
                        Ellithium.core.execution.listener.seleniumListener.resumeLogging();
                    }
                }
                return scoreShortlist(driver, queryFuture, hints != null ? hints : new Ellithium.core.ai.models.HealingHints(), locator,
                        actionType, query, null, fieldName, locatorValue, null, scan);
            }

            if (hints != null && !hints.isEmpty()) {
                HealOutcome shortlistHeal = scoreShortlist(driver, queryFuture, hints, locator,
                        actionType, query, callerMethod, fieldName, locatorValue, baseline, Map.of());
                if (shortlistHeal != null) return shortlistHeal;
                if (hints.isFromV8Pool()) {
                    // Exhaustive V8 pool candidate evaluation failed threshold or ambiguity margin;
                    // abstain cleanly from Tier 2 rather than re-evaluating the same page with full scan.
                    return null;
                }
            }

            HealOutcome outcome = scoreAndSelectCandidate(driver, queryFuture, baseline, locator,
                    actionType, query, callerMethod, fieldName, locatorValue, hints);
            return outcome;
        } finally {
            if (switchedFrame) {
                try { driver.switchTo().defaultContent(); } catch (Exception ignored) {}
            }
        }
    }

    /** Below this cosine a shortlist finalist carries no semantic signal — the Tier-1 token
     *  evidence was bad and the full page scan proceeds. */
    private static final double SHORTLIST_COSINE_FLOOR  = 0.50;
    /** top1−top2 margin needed to accept a shortlist winner on cosine alone; below it the
     *  finalists are too close for the fast path and the full DOM scan decides — it fuses the
     *  extra signals (strategy weight f2, baseline proximity f1) the shortlist pass lacks. */
    private static final double SHORTLIST_MARGIN_MIN    = 0.05;
    /** A single-candidate shortlist has no margin to lean on — accept only with this much
     *  standalone cosine corroboration. */
    private static final double SHORTLIST_SINGLE_ACCEPT = 0.60;

    /**
     * {query, embedded text}. With a baseline: the base query, embedded as is. At cold start: built from the parsed locator intent and the
     * call-site context; the dropdown option text helps the embedding but is runtime test data, so it is embedded and never recorded.
     */
    static String[] queryAndEmbedText(By locator, String actionType, String locatorValue, String callerMethod, ElementFingerprint baseline) {
        if (baseline != null) {
            String query = SemanticQueryBuilder.buildFromContext(actionType, locatorValue, callerMethod, baseline);
            return new String[]{query, query};
        }
        ColdIntent intent = ColdIntent.of(locator, actionType);
        // the call-site names are already in the intent's query text, filtered (code / test vocabulary, test-code callers, only for a
        // locator that names nothing): the raw caller method is never appended again
        String query = SemanticQueryBuilder.buildFromContext(actionType, intent.queryText(), null, null);
        return new String[]{query, intent.embeddingText(query)};
    }

    /** Scores the Tier-1 shortlist using batched ONNX embeddings and Neuro-Symbolic Score Fusion. */
    private static HealOutcome scoreShortlist(WebDriver driver,
                                              java.util.concurrent.CompletableFuture<float[]> queryFuture,
                                              Ellithium.core.ai.models.HealingHints hints,
                                              By brokenLocator, String actionType, String query,
                                              String callerMethod, String fieldName, String locatorValue,
                                              ElementFingerprint baseline, Map<WebElement, Double> scanCandidates) {
        SemanticLocatorResolver.ElementCategory cat = SemanticLocatorResolver.categorizeAction(actionType);
        String category = cat != null ? cat.name() : null;
        boolean isReadable = SemanticLocatorResolver.ElementCategory.READ == cat;
        String semanticMethodName = isReadable ? null : callerMethod;
        List<String> semanticNames = SemanticNameExtractor.extract(semanticMethodName, fieldName, locatorValue);
        Set<String> distinctiveTokens = new LinkedHashSet<>(SemanticNameExtractor.extractDistinctiveTokens(brokenLocator));
        if (baseline != null) {
            distinctiveTokens.addAll(SemanticNameExtractor.extractDistinctiveTokens(baseline));
        }
        if (distinctiveTokens.isEmpty() && locatorValue != null) {
            distinctiveTokens.addAll(SemanticNameExtractor.extractDistinctiveTokens(locatorValue));
        }

        List<Ellithium.core.ai.models.HealingHints.CandidateHint> originalShortlist = hints.shortlist();
        if (originalShortlist.isEmpty() && scanCandidates.isEmpty()) return null;

        record CandidateEntry(int poolIdx, WebElement el, Map<String, Object> attrs, double t1Score) {}
        List<CandidateEntry> entries = new ArrayList<>();

        // Check if any candidates lack attrs (legacy element-based hints)
        List<WebElement> needsFetchElements = new ArrayList<>();
        List<Integer> needsFetchIndices = new ArrayList<>();

        for (int i = 0; i < originalShortlist.size(); i++) {
            HealingHints.CandidateHint h = originalShortlist.get(i);
            if (h.attrs() != null || h.poolIdx() >= 0) {
                entries.add(new CandidateEntry(h.poolIdx(), h.element(), h.attrs(), h.score()));
            } else if (h.element() != null) {
                WebElement el = h.element();
                try {
                    el.isEnabled();
                } catch (org.openqa.selenium.StaleElementReferenceException stale) {
                    el = null;
                    if (h.locator() != null) {
                        try {
                            List<WebElement> refound = driver.findElements(h.locator());
                            if (refound.size() == 1) el = refound.get(0);
                        } catch (Exception ignored) {}
                    }
                } catch (Exception unusable) {
                    el = null;
                }
                if (el != null) {
                    needsFetchElements.add(el);
                    needsFetchIndices.add(entries.size());
                    entries.add(new CandidateEntry(-1, el, null, h.score()));
                }
            }
        }

        // cold start: page-scan candidates join the pool as element-only entries (attributes fetched in the same single batch below)
        final int poolEntries = entries.size();
        for (WebElement el : scanCandidates.keySet()) {
            if (el == null) continue;
            needsFetchElements.add(el);
            needsFetchIndices.add(entries.size());
            entries.add(new CandidateEntry(-1, el, null, 0.0));
        }

        if (entries.isEmpty()) return null;

        // Legacy fetch only for elements that lacked pre-harvested attributes
        if (!needsFetchElements.isEmpty()) {
            List<Map<String, Object>> legacyBatch;
            Ellithium.core.execution.listener.seleniumListener.suppressLogging();
            try {
                legacyBatch = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, needsFetchElements);
            } finally {
                Ellithium.core.execution.listener.seleniumListener.resumeLogging();
            }
            if (legacyBatch != null) {
                for (int k = 0; k < needsFetchElements.size() && k < legacyBatch.size(); k++) {
                    int entryIdx = needsFetchIndices.get(k);
                    CandidateEntry old = entries.get(entryIdx);
                    entries.set(entryIdx, new CandidateEntry(old.poolIdx(), old.el(), legacyBatch.get(k), old.t1Score()));
                }
            }
        }
        if (entries.size() > poolEntries) {
            // a scan candidate already in the word pool (same DOM path) is dropped before embedding: one entry per element
            java.util.Set<String> seenPaths = new java.util.HashSet<>();
            entries.removeIf(e -> !firstOfPath(seenPaths, e.attrs()));
        }

        float[] queryVector;
        try {
            queryVector = queryFuture.get(8, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return null;
        }
        if (queryVector == null) return null;

        // Micro-batched candidate embedding: gather uncached candidate docs (ZERO WebDriver round-trips for V8 pool!)
        float[][] entryVectors = new float[entries.size()][];
        List<String> uncachedDocs = new ArrayList<>();
        List<Integer> uncachedIndices = new ArrayList<>();
        List<String> candidateDocs = new ArrayList<>(entries.size());

        boolean docCacheOff = !ElementVectorCache.isDocCacheEnabled();
        ElementVectorCache vecCache = ElementVectorCache.getInstance();
        java.util.Map<String, float[]> callDocEmbeds = docCacheOff ? new java.util.HashMap<>() : null;

        for (int i = 0; i < entries.size(); i++) {
            CandidateEntry entry = entries.get(i);
            Map<String, Object> attrs = entry.attrs();
            String doc = (attrs != null) ? buildElementDocument(attrs, entry.el()) : (entry.el() != null ? buildElementDocument(entry.el()) : "");
            candidateDocs.add(doc);

            float[] docVector = null;
            if (!doc.isBlank()) {
                docVector = docCacheOff
                        ? callDocEmbeds.get(doc)
                        : vecCache.getByDoc(MODEL_VERSION + "|" + doc);
            }
            if (docVector != null) {
                entryVectors[i] = docVector;
            } else if (!doc.isBlank()) {
                uncachedDocs.add(doc);
                uncachedIndices.add(i);
            }
        }

        if (!uncachedDocs.isEmpty()) {
            List<float[]> batchEmbeds = new ArrayList<>(embedBatch(uncachedDocs, false));
            // a doc left without a vector (no session free in time under load) would silently drop its candidate from the pool, so the
            // decision would depend on machine load: embed the missing ones once more on this thread before scoring
            List<Integer> missing = new ArrayList<>();
            for (int k = 0; k < uncachedDocs.size(); k++) if (k >= batchEmbeds.size() || batchEmbeds.get(k) == null) missing.add(k);
            if (!missing.isEmpty()) {
                while (batchEmbeds.size() < uncachedDocs.size()) batchEmbeds.add(null);
                for (int k : missing) batchEmbeds.set(k, embedWithMaxLen(uncachedDocs.get(k), false, MAX_SEQ_LEN));
            }
            for (int k = 0; k < uncachedDocs.size() && k < batchEmbeds.size(); k++) {
                float[] vec = batchEmbeds.get(k);
                int origIdx = uncachedIndices.get(k);
                entryVectors[origIdx] = vec;
                if (vec != null) {
                    String origDoc = candidateDocs.get(origIdx);
                    if (!origDoc.isBlank()) {
                        if (docCacheOff) {
                            callDocEmbeds.put(origDoc, vec);
                        } else {
                            vecCache.putByDoc(MODEL_VERSION + "|" + origDoc, vec);
                        }
                    }
                }
            }
        }

        boolean semanticOnly = AIConfigLoader.isSemanticOnlyScoring();
        boolean hasBaseline = !semanticOnly && (baseline != null);
        boolean baselineHasLabel = hasBaseline && (!isBlankStr(baseline.getText())
                || !isBlankStr(baseline.getAriaLabel())
                || !isBlankStr(baseline.getPlaceholder())
                || !isBlankStr(baseline.getTitle())
                || !isBlankStr(baseline.getAlt())
                || !isBlankStr(baseline.getLabel()));
        double alpha = !hasBaseline ? 0.0 : (baselineHasLabel ? 0.35 : 0.50);

        record RawCandScore(int poolIdx, WebElement el, String doc, double cosine, double s1, double f2,
                            double baseFused, double coreFused, double landmarkBonus, double rareBonus,
                            double tieCtxBonus, Map<String, Object> attrs) {}
        record CandidateScoring(int poolIdx, WebElement el, String doc, double cosine, double s1, double f2,
                                double baseFused, double rankFused, double fused, double landmarkBonus,
                                double tieApplied, Map<String, Object> attrs) {}

        List<RawCandScore> rawScored = new ArrayList<>();
        double maxCoreFused = 0.0;
        // opt-in score decomposition (-Dai.score.trace=true): every term of the fused score per candidate, printed once per call
        final boolean scoreTrace = Boolean.getBoolean("ai.score.trace");
        final Map<Integer, String> traceTerms = scoreTrace ? new HashMap<>() : null;
        final Map<Integer, Double> tracePassive = scoreTrace ? new HashMap<>() : null;

        for (int i = 0; i < entries.size(); i++) {
            CandidateEntry entry = entries.get(i);
            float[] docVector = entryVectors[i];
            if (docVector == null) continue;
            double cosine = dotProduct(queryVector, docVector);
            double s1 = semanticOnly ? 0.0 : entry.t1Score();
            String doc = candidateDocs.get(i);

            // Compute f2 distinctive token and strategy weight from pre-harvested attributes
            Map<String, Object> attrs = entry.attrs();
            double f2 = Double.NaN;
            if (!semanticOnly) {
                double f2Distinctive = (attrs != null)
                        ? SemanticNameExtractor.distinctiveTokenOverlapScore(attrs, entry.el(), distinctiveTokens)
                        : (entry.el() != null ? SemanticNameExtractor.distinctiveTokenOverlapScore(null, entry.el(), distinctiveTokens) : Double.NaN);
                if (!hasBaseline && !Double.isNaN(f2Distinctive) && f2Distinctive > 0.40 && attrs != null
                        && !hasAnyNonClassDistinctiveOverlap(attrs, distinctiveTokens)) {
                    f2Distinctive = 0.40;
                }
                double rawAttrW = (attrs != null)
                        ? SemanticLocatorResolver.strategyWeightForAttrs(attrs, semanticNames)
                        : Double.NaN;
                double attrW = (rawAttrW <= 0.0) ? Double.NaN : rawAttrW;
                f2 = maxScore(attrW, f2Distinctive);
                // a page-scan candidate keeps the strategy weight of the resolver hit that found it (mutation / gold / silver), as in the full scan
                Double hitW = entry.el() != null ? scanCandidates.get(entry.el()) : null;
                if (hitW != null && hitW > 0.0) f2 = maxScore(f2, hitW);
            }

            // Signal agreement fusion + every post-fusion penalty/bonus: ONE pure function shared with offline tooling
            final String fLocatorValue = locatorValue; final var fSemanticNames = semanticNames; final var fDistinctive = distinctiveTokens;
            final Map<String, Object> fAttrs = attrs;
            FusionTerms terms = fusionTerms(baseline, attrs, cosine, s1, f2, alpha, semanticOnly, hasBaseline,
                    () -> !semanticOnly && !hasBaseline && cat == SemanticLocatorResolver.ElementCategory.CLICK
                            && fAttrs != null && isPassiveColdClickOnPositionalSelector(fAttrs, brokenLocator, fLocatorValue, fSemanticNames, fDistinctive));
            double cosineWithF2 = terms.cosineWithF2();
            double baseFused = terms.baseFused();
            double landmarkBonus = terms.landmarkBonus(), rareBonus = terms.rareBonus(), softTagBonus = terms.softTagBonus(),
                   consensusBonus = terms.consensusBonus(), tieCtxBonus = terms.tieCtxBonus();
            boolean contradicted = terms.contradicted(), opposingForm = terms.opposingForm(), opposingLandmark = terms.opposingLandmark();
            boolean numericContradicted = terms.numericContradicted(), autoIdContradicted = terms.autoIdContradicted(),
                    gridAnchorContradicted = terms.gridAnchorContradicted(), leadingTextContradicted = terms.leadingTextContradicted();

            double coreFused = baseFused + landmarkBonus + rareBonus + softTagBonus + consensusBonus;
            if (scoreTrace) {
                String pen = (contradicted || opposingForm)
                        ? ("-0.35:" + (numericContradicted ? "numericId " : "") + (autoIdContradicted ? "recycledAutoId " : "") + (gridAnchorContradicted ? "gridAnchor " : "")
                           + (leadingTextContradicted ? "leadingText " : "") + (opposingForm ? "opposingForm" : "")).trim()
                        : (opposingLandmark ? "-0.08:opposingLandmark" : "0");
                traceTerms.put(entry.poolIdx(), String.format(java.util.Locale.ROOT,
                        "cos=%.4f f2=%s cosF2=%.4f s1=%.4f alpha=%.2f base=%.4f pen=%s lm=%.3f tag=%.3f cons=%.3f rare=%.3f tieCtx=%.3f",
                        cosine, Double.isNaN(f2) ? "NaN" : String.format(java.util.Locale.ROOT, "%.4f", f2), cosineWithF2, s1, alpha,
                        (1.0 - alpha) * cosineWithF2 + (alpha * s1), pen.replace(' ', '+'), landmarkBonus, softTagBonus, consensusBonus, rareBonus, tieCtxBonus));
            }
            if (coreFused > maxCoreFused) maxCoreFused = coreFused;
            rawScored.add(new RawCandScore(entry.poolIdx(), entry.el(), doc, cosine, s1, f2,
                    baseFused, coreFused, landmarkBonus + consensusBonus, rareBonus, tieCtxBonus, attrs));
        }

        if (rawScored.isEmpty()) return null;

        if (!semanticOnly && hasBaseline && isInteractiveBaseline(baseline)) {
            String baseTxt = baseline.getText();
            boolean checkText = baseTxt != null && !baseTxt.isBlank();
            boolean hasInteractiveSibling = false;
            for (RawCandScore r : rawScored) {
                if (isInteractiveControlAttrs(r.attrs())) {
                    if (!checkText) {
                        if (r.s1 >= 0.35) { hasInteractiveSibling = true; break; }
                    } else {
                        String cTxt = strOf(r.attrs() != null ? r.attrs().get("text") : null);
                        if (cTxt != null && ElementFingerprint.textsEqualNormalizedIgnoreCase(baseTxt, cTxt)) {
                            hasInteractiveSibling = true; break;
                        }
                    }
                }
            }
            if (hasInteractiveSibling) {
                double newMax = 0.0;
                for (int ri = 0; ri < rawScored.size(); ri++) {
                    RawCandScore r = rawScored.get(ri);
                    if (isPassiveNonInteractiveContainer(r.attrs())) {
                        if (scoreTrace) tracePassive.put(r.poolIdx(), -0.12);
                        double penBase = Math.max(0.0, r.baseFused - 0.12);
                        double penCore = Math.max(0.0, r.coreFused - 0.12);
                        r = new RawCandScore(r.poolIdx, r.el, r.doc, r.cosine, r.s1, r.f2,
                                penBase, penCore, r.landmarkBonus, r.rareBonus, r.tieCtxBonus, r.attrs);
                        rawScored.set(ri, r);
                    }
                    if (r.coreFused > newMax) newMax = r.coreFused;
                }
                maxCoreFused = newMax;
            }
        }

        List<CandidateScoring> scored = new ArrayList<>(rawScored.size());
        for (RawCandScore r : rawScored) {
            boolean tieEligible = (maxCoreFused - r.coreFused <= 0.12) && (r.cosine >= 0.40 || r.s1 >= 0.45);
            double tieApplied = tieEligible ? r.tieCtxBonus : 0.0;
            double rankFused = r.coreFused + tieApplied;
            double clampedFused = Math.max(0.0, Math.min(1.0, rankFused));
            scored.add(new CandidateScoring(r.poolIdx, r.el, r.doc, r.cosine, r.s1, r.f2,
                    r.baseFused, rankFused, clampedFused, r.landmarkBonus, tieApplied, r.attrs));
            if (scoreTrace) {
                System.err.println("[SCORE-TRACE] loc=" + brokenLocator + " | idx=" + r.poolIdx() + " | " + traceTerms.get(r.poolIdx())
                        + String.format(java.util.Locale.ROOT, " passive=%.2f tieApplied=%.3f rank=%.4f", tracePassive.getOrDefault(r.poolIdx(), 0.0), tieApplied, rankFused));
            }
        }

        // cold start: candidates the action cannot act on leave the pool BEFORE the winner is chosen (so a valid runner-up can win), and the
        // call-site intent adds small preferences (option text present, value kind, interactive target, expected tag, container)
        final ColdIntent coldIntent = baseline != null ? null : ColdIntent.of(brokenLocator, actionType);
        if (coldIntent != null) {
            List<CandidateScoring> kept = new ArrayList<>(scored.size());
            java.util.Set<String> seenPaths = new java.util.HashSet<>();
            for (CandidateScoring c : scored) {
                double d = coldIntent.adjustment(c.attrs());
                if (Double.isInfinite(d)) continue;
                // the same element can arrive twice (a Tier-1 element hint and its harvested pool entry): one copy only, or it would be
                // its own runner-up and the margin would be zero
                if (!firstOfPath(seenPaths, c.attrs())) continue;
                d += coldRescueDelta(coldIntent, c.f2(), c.cosine(), c.rankFused(), c.attrs());
                if (d != 0.0) {
                    double rf = c.rankFused() + d;
                    c = new CandidateScoring(c.poolIdx(), c.el(), c.doc(), c.cosine(), c.s1(), c.f2(), c.baseFused(), rf,
                            Math.max(0.0, Math.min(1.0, rf)), c.landmarkBonus(), c.tieApplied(), c.attrs());
                }
                kept.add(c);
            }
            scored.clear();
            scored.addAll(kept);
            if (scored.isEmpty()) {
                Reporter.log("[TIER 2 - Shortlist] cold start: no candidate the action can act on -- deferring", LogLevel.DEBUG);
                return null;
            }
        }

        scored.sort((a, b) -> {
            int cmp = Double.compare(b.rankFused(), a.rankFused());
            if (cmp != 0) return cmp;
            if (baseline != null) {
                boolean am = baseline.dupOrdinalMatches(a.attrs()), bm = baseline.dupOrdinalMatches(b.attrs());
                if (am != bm) return am ? -1 : 1;
            }
            cmp = Double.compare(b.cosine(), a.cosine());
            if (cmp != 0) return cmp;
            return Integer.compare(a.poolIdx() < 0 ? Integer.MAX_VALUE : a.poolIdx(), b.poolIdx() < 0 ? Integer.MAX_VALUE : b.poolIdx());
        });

        if (hints != null) hints.setTier2PoolSize(scored.size());

        // ---- learned ranker (ai.fusion.mode=lgbm|logistic): ONE shared decision replaces the hand-tuned fused/margin gate; linear mode never enters this block ----
        final boolean parametricRank = ParametricFusion.activeForcedRanking();
        if (hasBaseline && (parametricRank || Ellithium.core.ai.fusion.FusionRuntime.active())) {
            List<Ellithium.core.ai.fusion.FusionDecision.Cand> fusionPool = new ArrayList<>(scored.size());
            for (CandidateScoring c : scored) fusionPool.add(new Ellithium.core.ai.fusion.FusionDecision.Cand(c.poolIdx(), c.attrs(), c.cosine()));
            Ellithium.core.ai.fusion.FusionDecision.Result fr = parametricRank
                    ? (TreeFusion.appliesTo(baseline) ? TreeFusion.decide(baseline, fusionPool) : ParametricFusion.decide(baseline, fusionPool))
                    : Ellithium.core.ai.fusion.FusionDecision.decide(baseline, fusionPool);
            if (fr != null) {
                String fusionMode = (parametricRank && TreeFusion.appliesTo(baseline)) ? "tree" : AIConfigLoader.getFusionMode();
                if (fr.accepted()) {
                    CandidateScoring w = scored.get(fr.index());
                    WebElement fusionEl = BaselineStore.resolveLivePoolCandidate(driver, w.poolIdx(), w.attrs(), w.el());
                    if (fusionEl != null) {
                        WebElement resolved = Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(fusionEl, actionType, driver);
                        if (!BaselineStore.isLiveElement(resolved)) {
                            WebElement refreshed = BaselineStore.resolveLivePoolCandidate(driver, -1, w.attrs(), null);
                            resolved = (refreshed != null) ? Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(refreshed, actionType, driver) : null;
                        }
                        if (resolved != null && BaselineStore.isLiveElement(resolved)) {
                            Reporter.log(String.format("[TIER 2 - Fusion %s] ranker winner accepted (p=%.3f, second=%.3f)", fusionMode, fr.p(), fr.pSecond()), LogLevel.INFO_GREEN);
                            HealingTelemetryStore.record(2, brokenLocator.toString(), w.doc(), fr.p(), true, query, category, "shortlist-fusion-" + fusionMode);
                            return HealOutcome.of(resolved, fr.p(), 2);
                        }
                    }
                }
                populateTier2TopCandidates(baseline, hints, scored, CandidateScoring::poolIdx, CandidateScoring::attrs, CandidateScoring::s1, CandidateScoring::cosine, CandidateScoring::fused);
                Reporter.log(String.format("[TIER 2 - Fusion %s] abstaining (p=%.3f, second=%.3f) -- deferring", fusionMode, fr.p(), fr.pSecond()), LogLevel.DEBUG);
                return null;
            }
        }

        CandidateScoring top1 = scored.get(0);
        CandidateScoring top2 = scored.size() > 1 ? scored.get(1) : null;

        // True rank consensus bonus: top1 must have highest cosine AND highest Tier 1 score
        CandidateScoring bestByCosine = top1;
        CandidateScoring bestByS1 = top1;
        for (CandidateScoring c : scored) {
            if (c.cosine() > bestByCosine.cosine()) bestByCosine = c;
            if (c.s1() > bestByS1.s1()) bestByS1 = c;
        }

        double rawMargin = (top2 == null) ? 1.0 : (top1.rankFused() - top2.rankFused());
        double minThr = AIConfigLoader.getOnnxSimilarityThreshold();
        double minMargin = AIConfigLoader.getAmbiguityMargin();
        double structDelta = (top2 == null) ? 0.0
                : ((top1.landmarkBonus() + top1.tieApplied()) - (top2.landmarkBonus() + top2.tieApplied()));
        boolean top1OpposingLandmark = top2 != null && baseline != null && top1.attrs() != null
                && ElementFingerprint.isOpposingSemanticLandmark(
                        baseline.effectiveLandmark(), strOf(top1.attrs().get("landmark")));
        boolean tieBrokenByBiEncoder = (top2 != null && isBiEncoderTieBreakAllowed(
                hasBaseline,
                Math.abs(top1.s1() - top2.s1()),
                top1.cosine() - top2.cosine(),
                minMargin)
                && !isPassiveContainerWithLowerS1(top1.attrs(), top1.s1(), top2.attrs(), top2.s1())
                && structDelta >= 0.0
                && !top1OpposingLandmark);
        boolean tieBrokenByContext = (top2 != null
                && Math.abs(top1.baseFused() - top2.baseFused()) <= 0.04
                && structDelta >= 0.035
                && top1.cosine() >= 0.65);
        boolean marginOk = (top2 == null)
                || (rawMargin >= minMargin)
                || tieBrokenByBiEncoder
                || tieBrokenByContext;

        double finalScore = top1.fused();
        if (hasBaseline && top1 == bestByCosine && top1 == bestByS1 && top1.cosine() >= 0.70 && top1.s1() >= 0.70) {
            finalScore = Math.min(1.0, finalScore + 0.05);
        }

        if (tieBrokenByBiEncoder) {
            Reporter.log(String.format(
                    "[TIER 2 - Shortlist] Bi-Encoder broke Tier 1 tie (cos1=%.3f, cos2=%.3f, delta=%.3f)",
                    top1.cosine(), top2.cosine(), top1.cosine() - top2.cosine()), LogLevel.INFO_GREEN);
        } else if (tieBrokenByContext) {
            Reporter.log(String.format(
                    "[TIER 2 - Shortlist] Structural/landmark context broke tight tie (delta=%.3f)",
                    structDelta), LogLevel.INFO_GREEN);
        }

        // Warm baseline + a real gate: the Bayes rule decides accept / abstain from (finalScore, rawMargin) alone, replacing threshold, margin and
        // tie-break checks. Cold start (no baseline) and forced Top-1 keep the rectangle below.
        // Inside the tree gate's domain (baseline with the structural signature, shortlist of at least the gate's minimum pool): the tree gate
        // decides accept / abstain instead of the Bayes gate, at the same cut c / (1 + c), and its ranked winner is returned. Smaller pools keep
        // the small-pool check; baselines without the signature keep the Bayes gate.
        TreeFusion.Gated tree = null;
        if (hasBaseline && BayesGate.active() && TreeFusion.appliesTo(baseline)) {
            List<Ellithium.core.ai.fusion.FusionDecision.Cand> treePool = new ArrayList<>(scored.size());
            for (CandidateScoring c : scored) treePool.add(new Ellithium.core.ai.fusion.FusionDecision.Cand(c.poolIdx(), c.attrs(), c.cosine()));
            tree = TreeFusion.gated(baseline, treePool);
        }
        final boolean bayesGate = tree == null && hasBaseline && BayesGate.active() && scored.size() >= BayesGate.minPool();
        final double pValid = tree != null ? tree.pValid() : (bayesGate ? BayesGate.posterior(finalScore, rawMargin) : Double.NaN);
        if ((tree != null || bayesGate) && hints != null) hints.setTier2Posterior(pValid);
        // cold start: a positional / opaque locator with no usable call-site context abstains instead of guessing among look-alikes
        // cold start: its own operating point above the configured one (no tie-break overrides: only score and margin are calibrated)
        final double coldThr = Math.max(minThr, COLD_MIN_SCORE), coldMargin = Math.max(minMargin, COLD_MIN_MARGIN);
        final boolean accept = coldAccept(coldIntent, top1.attrs(), coldIntent != null
                ? finalScore >= coldThr && (top2 == null || rawMargin >= coldMargin)
                : (tree != null || bayesGate) ? pValid >= BayesGate.acceptCut() : (finalScore >= minThr && marginOk));
        if (scoreTrace && coldIntent != null) {
            System.err.println("[SCORE-TRACE] cold loc=" + brokenLocator + " | query=" + query + " | kept=" + scored.size()
                    + String.format(java.util.Locale.ROOT, " | top=%.4f margin=%.4f thr=%.2f marginOk=%s accept=%s | ",
                            finalScore, rawMargin, coldThr, marginOk, accept)
                    + coldIntent);
        }

        if (accept) {
            // The gate decided to heal. Tree gate: its ranked winner is returned. Otherwise the ranker (parametric formula) only chooses WHICH
            // candidate is returned, and only among candidates that clear the same absolute floor (under either gate): a low-scoring ranked
            // winner never replaces the linear top candidate.
            CandidateScoring chosen = top1;
            String via = tree != null ? "shortlist-tree-gate" : bayesGate ? "shortlist-bayes" : "shortlist-fused";
            if (tree != null) {
                chosen = scored.get(tree.index());
            } else if (hasBaseline && ParametricFusion.activeRanking()) {
                List<Ellithium.core.ai.fusion.FusionDecision.Cand> rankPool = new ArrayList<>(scored.size());
                for (CandidateScoring c : scored) rankPool.add(new Ellithium.core.ai.fusion.FusionDecision.Cand(c.poolIdx(), c.attrs(), c.cosine()));
                boolean treeRank = TreeFusion.appliesTo(baseline);
                Ellithium.core.ai.fusion.FusionDecision.Result pr = treeRank ? TreeFusion.decide(baseline, rankPool) : ParametricFusion.decide(baseline, rankPool);
                if (pr != null && scored.get(pr.index()) != top1 && takeParametricWinner(scored.get(pr.index()).fused(), minThr)) {
                    chosen = scored.get(pr.index());
                    via = (bayesGate ? "shortlist-bayes-" : "shortlist-fused-") + (treeRank ? "tree" : "parametric");
                }
            }
            double chosenScore = (tree != null || bayesGate) ? BayesGate.reportedScore(pValid, BayesGate.acceptCut(), minThr)
                    : (chosen == top1) ? finalScore : chosen.fused();
            // Resolve element pointer cleanly with stale-pool recovery onto unique compact locators
            WebElement winnerEl = BaselineStore.resolveLivePoolCandidate(
                    driver, chosen.poolIdx(), chosen.attrs(), chosen.el());
            if (winnerEl != null) {
                WebElement resolved = Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(winnerEl, actionType, driver);
                if (!BaselineStore.isLiveElement(resolved)) {
                    WebElement refreshed = BaselineStore.resolveLivePoolCandidate(driver, -1, chosen.attrs(), null);
                    resolved = (refreshed != null) ? Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(refreshed, actionType, driver) : null;
                }
                if (resolved != null && BaselineStore.isLiveElement(resolved)) {
                    Reporter.log(String.format(
                            "[TIER 2 - Shortlist] Neuro-symbolic winner accepted (fused=%.3f, cos=%.3f, s1=%.3f, marginOk=true, via=%s)",
                            chosenScore, chosen.cosine(), chosen.s1(), via), LogLevel.INFO_GREEN);
                    HealingTelemetryStore.record(2, brokenLocator.toString(), chosen.doc(), chosenScore, true,
                            query, category, via);
                    return HealOutcome.of(resolved, chosenScore, 2);
                }
            }
        }

        populateTier2TopCandidates(
                baseline,
                hints,
                scored,
                CandidateScoring::poolIdx,
                CandidateScoring::attrs,
                CandidateScoring::s1,
                CandidateScoring::cosine,
                CandidateScoring::fused);

        if (hints.isFromV8Pool()) {
            Reporter.log(String.format(
                    "[TIER 2 - Shortlist] V8 candidate pool failed ambiguity margin (fused=%.3f, minThr=%.2f, marginOk=%b) — abstaining cleanly",
                    finalScore, minThr, marginOk), LogLevel.DEBUG);
            return null;
        }

        Reporter.log(String.format(
                "[TIER 2 - Shortlist] Top fused score %.3f below floor %.2f or margin unsatisfied — deferring to full DOM scan",
                finalScore, minThr), LogLevel.DEBUG);
        return null;
    }

    private static <T> void populateTier2TopCandidates(
            ElementFingerprint baseline,
            HealingHints hints,
            java.util.List<T> scored,
            java.util.function.ToIntFunction<T> poolIdxFn,
            java.util.function.Function<T, Map<String, Object>> attrsFn,
            java.util.function.ToDoubleFunction<T> s1Fn,
            java.util.function.ToDoubleFunction<T> cosFn,
            java.util.function.ToDoubleFunction<T> fusedFn) {
        if (hints == null || scored == null || scored.isEmpty()) return;
        int k = TIER3_SHORTLIST_SIZE;
        int n = scored.size();
        double[] cosArr = new double[n], s1Arr = new double[n], ctxArr = new double[n];
        for (int i = 0; i < n; i++) {
            T it = scored.get(i);
            cosArr[i] = cosFn.applyAsDouble(it);
            s1Arr[i] = s1Fn.applyAsDouble(it);
            ctxArr[i] = tier3ContextScore(baseline, attrsFn.apply(it));
        }
        int[] picked = selectTier3Shortlist(n, cosArr, s1Arr, ctxArr, k);
        java.util.List<HealingHints.Tier2Candidate> top = new java.util.ArrayList<>(picked.length);
        for (int i = 0; i < picked.length; i++) {
            T item = scored.get(picked[i]);
            Map<String, Object> attrs = attrsFn.apply(item);
            By loc = HealingHints.compactLocatorFromAttrs(attrs);
            String locHint = loc != null ? loc.toString() : "";
            String tag = HealingHints.firstNonBlank(attrs, "tag", "tagName");
            String text = HealingHints.firstNonBlank(attrs, "text", "innerText", "value");
            if (text.length() > 120) text = text.substring(0, 117) + "...";
            String id = HealingHints.firstNonBlank(attrs, "id");
            String name = HealingHints.firstNonBlank(attrs, "name");
            String href = HealingHints.cleanHref(HealingHints.firstNonBlank(attrs, "href"));
            String aria = HealingHints.firstNonBlank(attrs, "aria", "aria-label", "ariaLabel");
            if (aria.length() > 100) aria = aria.substring(0, 97) + "...";
            String keyClasses = HealingHints.cleanKeyClasses(HealingHints.firstNonBlank(attrs, "class", "className"));
            String landmark = HealingHints.firstNonBlank(attrs, "landmark");
            String neighborText = HealingHints.firstNonBlank(attrs, "neighbor_text", "neighborText");
            String nearestHeading = HealingHints.firstNonBlank(attrs, "nearest-heading", "nearestHeading");
            String parentTagVal = HealingHints.firstNonBlank(attrs, "parent-tag");
            if (neighborText.length() > 90) neighborText = neighborText.substring(0, 87) + "...";
            if (landmark.length() > 90) landmark = landmark.substring(0, 87) + "...";
            double s1 = s1Fn.applyAsDouble(item);
            if (Double.isNaN(s1)) s1 = 0.0;
            double cos = cosFn.applyAsDouble(item);
            if (Double.isNaN(cos)) cos = 0.0;
            double fused = fusedFn.applyAsDouble(item);
            if (Double.isNaN(fused)) fused = 0.0;
            top.add(new HealingHints.Tier2Candidate(
                    i + 1,
                    poolIdxFn.applyAsInt(item),
                    tag,
                    locHint,
                    text,
                    id,
                    name,
                    href,
                    aria,
                    keyClasses,
                    landmark,
                    neighborText,
                    nearestHeading,
                    parentTagVal,
                    s1,
                    cos,
                    fused,
                    attrs
            ));
        }
        hints.setTier2TopCandidates(top);
    }

    private static final java.util.regex.Pattern CTX_TOKEN = java.util.regex.Pattern.compile("[a-z0-9]{2,}");

    private static java.util.Set<String> ctxTokens(String s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (s == null) return out;
        java.util.regex.Matcher m = CTX_TOKEN.matcher(s.toLowerCase(java.util.Locale.ROOT));
        while (m.find()) out.add(m.group());
        return out;
    }

    /**
     * Context view of the Tier-3 shortlist (no coordinates): Jaccard overlap of the candidate's and the baseline's neighbour-text tokens,
     * + 0.25 when both sit in the same landmark. 0 without a baseline.
     */
    static double tier3ContextScore(ElementFingerprint baseline, Map<String, Object> attrs) {
        if (baseline == null || attrs == null) return 0.0;
        java.util.Set<String> b = ctxTokens(baseline.getNeighborText());
        Object cn = attrs.get("neighbor_text");
        if (cn == null) cn = attrs.get("neighborText");
        java.util.Set<String> c = ctxTokens(cn == null ? null : cn.toString());
        java.util.Set<String> union = new java.util.HashSet<>(b); union.addAll(c);
        double j = 0.0;
        if (!union.isEmpty()) {
            java.util.Set<String> inter = new java.util.HashSet<>(b); inter.retainAll(c);
            j = (double) inter.size() / union.size();
        }
        String bl = baseline.getLandmark();
        Object cl = attrs.get("landmark");
        return j + ((bl != null && !bl.isBlank() && cl != null && bl.equals(cl.toString())) ? 0.25 : 0.0);
    }

    /** Candidates sent to Tier 3: the multi-view quota shortlist (fused top + best by cosine, by s1 and by context). */
    private static final int TIER3_SHORTLIST_SIZE = 15;

    /**
     * Indices (in fused order) of the Tier-3 shortlist. {@code quota}: 40% of k by fused rank, the rest split evenly over the best by cosine,
     * by s1 and by the context view, skipping duplicates (ties: lower fused index first), topped up by fused rank. Otherwise the first k.
     * Chosen on the training corpus (quota-15 keeps more Tier-2 misses in the shortlist than the fused top 15). Shortlist only: no Tier-1/2
     * decision reads it.
     */
    static int[] selectTier3Shortlist(int n, double[] cos, double[] s1, double[] ctx, int k) {
        int limit = Math.min(k, n);
        if (n <= k) {
            int[] out = new int[limit];
            for (int i = 0; i < limit; i++) out[i] = i;
            return out;
        }
        int fusedQuota = (int) Math.round(0.4 * k), each = (k - fusedQuota) / 3;
        fusedQuota = k - 3 * each;
        java.util.LinkedHashSet<Integer> chosen = new java.util.LinkedHashSet<>();
        for (int i = 0; i < fusedQuota; i++) chosen.add(i);
        for (double[] view : new double[][]{cos, s1, ctx}) {
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            java.util.Arrays.sort(order, (x, y) -> {
                int c = Double.compare(nz(view[y]), nz(view[x]));
                return c != 0 ? c : Integer.compare(x, y);
            });
            int added = 0;
            for (int i = 0; i < n && added < each; i++) if (chosen.add(order[i])) added++;
        }
        for (int i = 0; i < n && chosen.size() < limit; i++) chosen.add(i);
        return chosen.stream().mapToInt(Integer::intValue).sorted().toArray();
    }

    private static double nz(double v) { return Double.isNaN(v) ? Double.NEGATIVE_INFINITY : v; }

    /** The parametric winner replaces the linear top candidate only when its own fused score clears the configured accept floor. */
    static boolean takeParametricWinner(double winnerFused, double acceptFloor) {
        return winnerFused >= acceptFloor;
    }

    static boolean isBiEncoderTieBreakAllowed(
            boolean hasBaseline, double s1Delta, double cosDelta, double minMargin) {
        return hasBaseline
                && minMargin > 0.0
                && s1Delta < 0.02
                && cosDelta >= Math.max(minMargin, 0.015);
    }

    private static final java.util.Set<String> PASSIVE_CONTAINER_TAGS = java.util.Set.of(
            "div", "section", "p", "ul", "li", "article", "span"
    );

    private static boolean isInteractiveBaseline(ElementFingerprint b) {
        if (b == null) return false;
        String tag = b.getTagName() != null ? b.getTagName().trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (Ellithium.core.ai.internal.ControlVocabulary.BASELINE_CONTROL_TAGS.contains(tag)) return true;
        String role = b.getRole() != null ? b.getRole().trim().toLowerCase(java.util.Locale.ROOT) : "";
        return Ellithium.core.ai.internal.ControlVocabulary.BASELINE_CONTROL_ROLES.contains(role);
    }

    private static boolean isPassiveNonInteractiveContainer(Map<String, Object> attrs) {
        if (attrs == null) return false;
        String tag = strOf(attrs.get("tag"));
        if (tag == null || !PASSIVE_CONTAINER_TAGS.contains(tag.trim().toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        if (isInteractiveControlAttrs(attrs)) return false;
        if (!isBlankStr(strOf(attrs.get("onclick"))) || !isBlankStr(strOf(attrs.get("id")))
                || !isBlankStr(strOf(attrs.get("name"))) || !isBlankStr(strOf(attrs.get("data-testid")))
                || !isBlankStr(strOf(attrs.get("data-test"))) || !isBlankStr(strOf(attrs.get("data-cy")))
                || !isBlankStr(strOf(attrs.get("data-qa")))) {
            return false;
        }
        String tb = strOf(attrs.get("tabindex"));
        return tb == null || tb.isBlank() || "-1".equals(tb.trim());
    }

    private static boolean isInteractiveControlAttrs(Map<String, Object> attrs) {
        if (attrs == null) return false;
        String tag = strOf(attrs.get("tag"));
        if (tag != null) {
            if (Ellithium.core.ai.internal.ControlVocabulary.NATIVE_CONTROL_TAGS.contains(tag.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        String role = strOf(attrs.get("role"));
        if (role != null) {
            if (Ellithium.core.ai.internal.ControlVocabulary.CORE_CONTROL_ROLES.contains(role.trim().toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPassiveContainerWithLowerS1(
            Map<String, Object> top1Attrs, double s1Top1,
            Map<String, Object> top2Attrs, double s1Top2) {
        if (top1Attrs == null || top2Attrs == null) return false;
        String tag1 = strOf(top1Attrs.get("tag"));
        if (tag1 == null || !PASSIVE_CONTAINER_TAGS.contains(tag1.trim().toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        if (isInteractiveControlAttrs(top1Attrs)) return false;
        return isInteractiveControlAttrs(top2Attrs) && s1Top1 < s1Top2;
    }

    private static boolean isPassiveColdClickOnPositionalSelector(
            Map<String, Object> attrs, By brokenLocator, String locatorValue,
            List<String> semanticNames, Set<String> distinctiveTokens) {
        if (attrs == null) return false;
        String tag = strOf(attrs.get("tag"));
        if (tag == null || !PASSIVE_CONTAINER_TAGS.contains(tag.trim().toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        if (isInteractiveControlAttrs(attrs)) return false;
        if (!isBlankStr(strOf(attrs.get("id"))) || !isBlankStr(strOf(attrs.get("name")))
                || !isBlankStr(strOf(attrs.get("data-testid"))) || !isBlankStr(strOf(attrs.get("data-test")))
                || !isBlankStr(strOf(attrs.get("aria-label"))) || !isBlankStr(strOf(attrs.get("onclick")))) {
            return false;
        }
        String tb = strOf(attrs.get("tabindex"));
        if (tb != null && !tb.isBlank() && !"-1".equals(tb.trim())) return false;

        String expr = locatorValue != null && !locatorValue.isBlank()
                ? locatorValue
                : (brokenLocator != null ? brokenLocator.toString() : "");
        String exprLow = expr.toLowerCase(java.util.Locale.ROOT);
        boolean positional = exprLow.contains(":nth") || exprLow.contains(" > ")
                || exprLow.contains("[style") || exprLow.contains("nth-child")
                || exprLow.contains("nth-of-type") || exprLow.matches(".*\\[\\d+].*");
        if (!positional) return false;

        String text = strOf(attrs.get("text"));
        if (isBlankStr(text)) return false;
        Set<String> queryWords = new java.util.HashSet<>();
        if (distinctiveTokens != null) {
            for (String dt : distinctiveTokens) {
                if (dt != null && !dt.isBlank()) queryWords.add(dt.toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (semanticNames != null) {
            for (String sn : semanticNames) {
                if (sn == null || sn.isBlank()) continue;
                for (String w : sn.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
                    if (w.length() >= 2) queryWords.add(w);
                }
            }
        }
        for (String w : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (w.length() >= 2 && queryWords.contains(w)) {
                return false;
            }
        }
        return true;
    }

    private static final String[] NON_CLASS_DISTINCTIVE_KEYS = {
            "id", "name", "data-testid", "data-test", "data-cy", "data-qa",
            "aria-label", "placeholder", "title", "value", "text",
            "resource-id", "accessibility-id", "alt", "href"
    };

    private static boolean hasAnyNonClassDistinctiveOverlap(Map<String, Object> attrs, Set<String> distinctiveTokens) {
        if (attrs == null || distinctiveTokens == null || distinctiveTokens.isEmpty()) return false;
        for (String key : NON_CLASS_DISTINCTIVE_KEYS) {
            String val = strOf(attrs.get(key));
            if (val == null || val.isBlank()) continue;
            String low = val.toLowerCase(java.util.Locale.ROOT);
            for (String tok : distinctiveTokens) {
                if (tok != null && tok.length() >= 2 && low.contains(tok.toLowerCase(java.util.Locale.ROOT))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Embeds text into a 384-dim L2-normalised float vector.
     *
     * @param text    The text to embed
     * @param isQuery True for queries (BGE prefix applied); false for element documents
     * @return L2-normalised float[384], or null on any failure
     */
    static float[] embed(String text, boolean isQuery) {
        return embedWithMaxLen(text, isQuery, MAX_SEQ_LEN);
    }

    /** Query vectors by (length, model, text); bounded and cleared when full. */
    private static final java.util.concurrent.ConcurrentHashMap<String, float[]> QUERY_VECTORS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int QUERY_VECTORS_MAX = 512;

    /**
     * Embeds a single text using an unpadded {@code [1, seqLen]} ONNX tensor with single-flight
     * coalescing across concurrent callers so shared documents never stampede the ONNX pool.
     */
    static float[] embedWithMaxLen(String text, boolean isQuery, int maxAllowed) {
        if (!available || ortEnvironment == null || tokenizer == null || text == null) return null;
        String sfKey = (isQuery ? "Q|" : "D|") + maxAllowed + "|" + MODEL_VERSION + "|" + text;
        // the same query is re-embedded by every retry / cascade pass of one heal: reuse the vector (embeddings are
        // deterministic, as the shared doc cache already relies on); a copy is returned so no caller can alias it
        final boolean reuseQuery = isQuery && Ellithium.core.ai.scoring.ElementVectorCache.isDocCacheEnabled();
        if (reuseQuery) {
            float[] known = QUERY_VECTORS.get(sfKey);
            if (known != null) return known.clone();
        }
        java.util.concurrent.CompletableFuture<float[]> existing = IN_FLIGHT_EMBEDS.get(sfKey);
        if (existing != null) {
            try {
                float[] coalesced = existing.get(SESSION_ACQUIRE_TIMEOUT_MS + 2_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (coalesced != null) return coalesced;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception ignored) {}
        }

        java.util.concurrent.CompletableFuture<float[]> mine = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<float[]> racer = IN_FLIGHT_EMBEDS.putIfAbsent(sfKey, mine);
        if (racer != null) {
            try {
                float[] coalesced = racer.get(SESSION_ACQUIRE_TIMEOUT_MS + 2_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (coalesced != null) return coalesced;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception ignored) {}
            return executeUnpaddedEmbed(text, isQuery, maxAllowed);
        }

        try {
            float[] vec = executeUnpaddedEmbed(text, isQuery, maxAllowed);
            if (!isQuery && vec != null) {
                ElementVectorCache.putSharedDoc(MODEL_VERSION + "|" + text, vec);
            }
            if (reuseQuery && vec != null) {
                if (QUERY_VECTORS.size() >= QUERY_VECTORS_MAX) QUERY_VECTORS.clear();
                QUERY_VECTORS.put(sfKey, vec.clone());
            }
            mine.complete(vec);
            return vec;
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            if (t instanceof Error err) throw err;
            return null;
        } finally {
            IN_FLIGHT_EMBEDS.remove(sfKey, mine);
        }
    }

    private static float[] executeUnpaddedEmbed(String text, boolean isQuery, int maxAllowed) {
        if (!available || ortEnvironment == null || tokenizer == null) return null;
        Object session;
        try {
            session = SESSION_POOL.poll(SESSION_ACQUIRE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (session == null) {
            Reporter.log("[LOCAL AI MODEL] embed: no ONNX session available after "
                    + SESSION_ACQUIRE_TIMEOUT_MS + "ms (pool=" + SESSION_POOL_SIZE
                    + ") — raise -Dellithium.ai.onnxSessionPoolSize to match test parallelism", LogLevel.WARN);
            return null;
        }
        EMBED_IN_FLIGHT.incrementAndGet();
        Object env = ortEnvironment, tok = tokenizer;
        if (env == null || tok == null) {
            EMBED_IN_FLIGHT.decrementAndGet();
            if (available) SESSION_POOL.offer(session);
            else closeQuietly(session);
            return null;
        }
        String input = isQuery ? BGE_QUERY_PREFIX + text : text;
        Object tIds = null, tMask = null, tType = null, result = null;
        try {
            Object encoding = mEncode.invoke(tok, input);

            long[] ids     = (long[]) mGetIds.invoke(encoding);
            long[] mask    = (long[]) mGetMask.invoke(encoding);
            long[] typeIds = (long[]) mGetTypes.invoke(encoding);

            int seqLen = Math.min(Math.min(Math.min(ids.length, mask.length), typeIds.length), maxAllowed);
            long[] idsT  = (seqLen == ids.length)     ? ids     : java.util.Arrays.copyOf(ids, seqLen);
            long[] maskT = (seqLen == mask.length)    ? mask    : java.util.Arrays.copyOf(mask, seqLen);
            long[] typeT = (seqLen == typeIds.length) ? typeIds : java.util.Arrays.copyOf(typeIds, seqLen);

            if (ids.length > maxAllowed && seqLen > 0) {
                idsT[seqLen - 1] = 102L;
            }

            long[] shape = {1L, (long) seqLen};
            tIds  = mCreateTensor.invoke(null, env, LongBuffer.wrap(idsT),  shape);
            tMask = mCreateTensor.invoke(null, env, LongBuffer.wrap(maskT), shape);
            tType = mCreateTensor.invoke(null, env, LongBuffer.wrap(typeT), shape);

            Map<String, Object> inputs = new LinkedHashMap<>();
            inputs.put("input_ids",      tIds);
            inputs.put("attention_mask", tMask);
            inputs.put("token_type_ids", tType);

            // Each thread holds its own session from the pool — no lock needed.
            float[] pooled;
            {
                try {
                    result = mSessionRun.invoke(session, inputs);
                    Object onnxValue = null;
                    for (Object entry : (Iterable<?>) result) {
                        Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
                        String name = e.getKey() != null ? e.getKey().toString() : "";
                        if ("last_hidden_state".equals(name) || "token_embeddings".equals(name)) {
                            onnxValue = e.getValue(); break;
                        }
                        if (onnxValue == null) onnxValue = e.getValue();
                    }
                    if (onnxValue == null) return null;
                    Object rawTensor = mOnnxGetValue.invoke(onnxValue);
                    if (rawTensor instanceof float[][][]) {
                        pooled = clsPool(((float[][][]) rawTensor)[0]);
                    } else if (rawTensor instanceof float[][]) {
                        pooled = ((float[][]) rawTensor)[0].clone();
                    } else {
                        return null;
                    }
                } finally {
                    closeQuietly(result);
                    result = null;
                }
            }

            return l2Normalize(pooled);

        } catch (Exception ex) {
            Reporter.log("[LOCAL AI MODEL] embed failed: " + ex.getMessage(), LogLevel.WARN);
            return null;
        } finally {
            EMBED_IN_FLIGHT.decrementAndGet();
            if (available && session != null) SESSION_POOL.offer(session);
            else closeQuietly(session);
            closeQuietly(result);
            closeQuietly(tIds);
            closeQuietly(tMask);
            closeQuietly(tType);
        }
    }

    public static List<float[]> embedBatch(List<String> texts, boolean isQuery) {
        if (texts == null || texts.isEmpty()) return List.of();
        int maxAllowed = MAX_SEQ_LEN;
        if (texts.size() == 1) {
            float[] single = embedWithMaxLen(texts.get(0), isQuery, maxAllowed);
            return single != null ? List.of(single) : List.of();
        }

        // Deduplicate unique strings and run unpadded B=1 inference across pooled ORT sessions
        // so Warm vs Cold caching is bit-identical with zero padded-batch quantization drift.
        java.util.Map<String, Integer> uniqueIndex = new java.util.LinkedHashMap<>();
        List<String> uniqueTexts = new ArrayList<>(texts.size());
        int[] origToUnique = new int[texts.size()];
        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i);
            Integer idx = uniqueIndex.get(t);
            if (idx == null) {
                idx = uniqueTexts.size();
                uniqueIndex.put(t, idx);
                uniqueTexts.add(t);
            }
            origToUnique[i] = idx;
        }

        if (uniqueTexts.size() == 1) {
            float[] single = embedWithMaxLen(uniqueTexts.get(0), isQuery, maxAllowed);
            List<float[]> results = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                results.add(single);
            }
            return results;
        }

        float[][] uniqueResults = new float[uniqueTexts.size()][];
        int activeCallers = ACTIVE_BATCH_CALLERS.incrementAndGet();
        try {
            // Only fan out onto EMBED_POOL when idle session capacity remains beyond active callers;
            // avoids N×M oversubscription when many parallel test threads hit Tier 2 together.
            int freeBudget = Math.max(0, SESSION_POOL_SIZE - activeCallers);
            int extraWorkers = Math.min(uniqueTexts.size() - 1, Math.min(SESSION_POOL.size(), freeBudget));
            java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger(0);
            List<java.util.concurrent.CompletableFuture<Void>> futs = new ArrayList<>(extraWorkers);
            for (int w = 0; w < extraWorkers; w++) {
                futs.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
                    int idx;
                    while ((idx = next.getAndIncrement()) < uniqueTexts.size()) {
                        uniqueResults[idx] = embedWithMaxLen(uniqueTexts.get(idx), isQuery, maxAllowed);
                    }
                }, EMBED_POOL));
            }
            int idx;
            while ((idx = next.getAndIncrement()) < uniqueTexts.size()) {
                uniqueResults[idx] = embedWithMaxLen(uniqueTexts.get(idx), isQuery, maxAllowed);
            }
            for (java.util.concurrent.CompletableFuture<Void> f : futs) {
                try { f.join(); } catch (Exception ignored) {}
            }
        } finally {
            ACTIVE_BATCH_CALLERS.decrementAndGet();
        }

        List<float[]> results = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            results.add(uniqueResults[origToUnique[i]]);
        }
        return results;
    }

    /** Close an AutoCloseable (OnnxTensor / OrtSession.Result) without throwing — frees native memory. */
    private static void closeQuietly(Object o) {
        if (o instanceof AutoCloseable c) {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static final String[] CANDIDATE_SELECTORS = {
        "button, a, input, select, textarea, summary, "
            + "[role='button'], [role='link'], [role='tab'], [role='menuitem'], "
            + "[role='checkbox'], [role='radio'], [role='switch'], [role='option'], "
            + "[role='gridcell'], [role='cell'], [role='treeitem'], td, th, [onclick]",
        "[role='alert'], [role='status'], [role='heading'], [role='log'], "
            + "h1, h2, h3, h4, h5, h6, label, legend",
        "[data-testid], [data-test], [data-cy], [aria-label], [placeholder], [title], [name], [id]",
        "p, li, dt, dd, article, section, aside, span, div",
    };

    static HealOutcome scoreAndSelectCandidate(WebDriver driver,
                                               java.util.concurrent.CompletableFuture<float[]> queryFuture,
                                               ElementFingerprint baseline,
                                               By brokenLocator, String actionType,
                                                       String query,
                                                       String callerMethod, String fieldName,
                                                       String locatorValue) {
        return scoreAndSelectCandidate(driver, queryFuture, baseline, brokenLocator, actionType,
                query, callerMethod, fieldName, locatorValue, null);
    }

    static HealOutcome scoreAndSelectCandidate(WebDriver driver,
                                               java.util.concurrent.CompletableFuture<float[]> queryFuture,
                                               ElementFingerprint baseline,
                                               By brokenLocator, String actionType,
                                                       String query,
                                                       String callerMethod, String fieldName,
                                                       String locatorValue,
                                                       HealingHints hints) {
        SemanticLocatorResolver.ElementCategory cat =
                SemanticLocatorResolver.categorizeAction(actionType);
        String category      = cat != null ? cat.name() : null;
        boolean isReadable    = SemanticLocatorResolver.ElementCategory.READ == cat;
        double  threshold     = AIConfigLoader.getOnnxSimilarityThreshold();
        int     maxCandidates = AIConfigLoader.getOnnxMaxCandidates();

        String semanticMethodName = isReadable ? null : callerMethod;
        List<String> semanticNames =
                SemanticNameExtractor.extract(semanticMethodName, fieldName, locatorValue);

        Set<String> distinctiveTokens = new LinkedHashSet<>(SemanticNameExtractor.extractDistinctiveTokens(brokenLocator));
        if (baseline != null) {
            distinctiveTokens.addAll(SemanticNameExtractor.extractDistinctiveTokens(baseline));
        }
        if (distinctiveTokens.isEmpty() && locatorValue != null) {
            distinctiveTokens.addAll(SemanticNameExtractor.extractDistinctiveTokens(locatorValue));
        }

        java.util.HashMap<WebElement, Double> resolverWeights = new java.util.HashMap<>();
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        List<WebElement> candidates;
        List<Map<String, Object>> batch;
        try {
            List<WebElement> resolverEls = new ArrayList<>();
            for (Ellithium.core.ai.models.SemanticHit hit : SemanticLocatorResolver.findSemanticHits(
                    driver, callerMethod, fieldName, actionType, locatorValue, baseline)) {
                resolverEls.add(hit.element);
                Double prev = resolverWeights.get(hit.element);
                if (prev == null || prev < hit.tierWeight) resolverWeights.put(hit.element, hit.tierWeight);
            }
            candidates = mergeCandidates(resolverEls, collectCandidates(driver, baseline, actionType));
            batch = fetchCandidateAttributes(driver, candidates);
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }

        // DOM collection done — now join the query embedding started concurrently above.
        float[] queryVector;
        try {
            queryVector = queryFuture.get(8, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return null;
        }
        if (queryVector == null) return null;

        record CandidateSlot(WebElement el, Map<String, Object> attrs, boolean isResolver, double f2pre, boolean matchesDistinctive) {}

        final int maxResolverCandidates = Math.min(resolverWeights.size(), 8);

        List<CandidateSlot> slots = new ArrayList<>(Math.min(candidates.size(), maxCandidates + maxResolverCandidates));
        for (int i = 0; i < candidates.size(); i++) {
            WebElement candidate = candidates.get(i);
            Map<String, Object> attrs = (batch != null && i < batch.size()) ? batch.get(i) : null;
            if (batch != null && attrs == null) continue;
            if (attrs != null && Boolean.FALSE.equals(attrs.get("visible"))) continue;
            if (cat == SemanticLocatorResolver.ElementCategory.TYPE && attrs != null) {
                String tag = strOf(attrs.get("tag"));
                if ("label".equalsIgnoreCase(tag) || "h1".equalsIgnoreCase(tag) || "h2".equalsIgnoreCase(tag)
                        || "h3".equalsIgnoreCase(tag) || "h4".equalsIgnoreCase(tag) || "h5".equalsIgnoreCase(tag)
                        || "h6".equalsIgnoreCase(tag) || "p".equalsIgnoreCase(tag)) {
                    Object ce = attrs.get("contenteditable");
                    if (!"true".equalsIgnoreCase(strOf(ce)) && !"".equals(strOf(ce))) {
                        continue;
                    }
                }
            }
            double f2Distinctive = SemanticNameExtractor.distinctiveTokenOverlapScore(attrs, candidate, distinctiveTokens);
            boolean matchesDistinctive = !Double.isNaN(f2Distinctive);
            boolean isResolver = resolverWeights.containsKey(candidate);
            double rawAttrW = (attrs != null)
                    ? SemanticLocatorResolver.strategyWeightForAttrs(attrs, semanticNames)
                    : Double.NaN;
            double attrW = (rawAttrW <= 0.0) ? Double.NaN : rawAttrW;
            Double hitW  = resolverWeights.get(candidate);
            double f2pre = maxScore(attrW, hitW == null ? Double.NaN : hitW);
            f2pre = maxScore(f2pre, f2Distinctive);
            slots.add(new CandidateSlot(candidate, attrs, isResolver, f2pre, matchesDistinctive));
        }
        slots.sort((a, b) -> {
            if (a.matchesDistinctive != b.matchesDistinctive) return a.matchesDistinctive ? -1 : 1;
            if (a.isResolver != b.isResolver) return a.isResolver ? -1 : 1;
            boolean aNaN = Double.isNaN(a.f2pre), bNaN = Double.isNaN(b.f2pre);
            if (aNaN && bNaN) return 0;
            if (aNaN) return 1;
            if (bNaN) return -1;
            return Double.compare(b.f2pre, a.f2pre);
        });

        WebElement bestElement = null;
        String     bestDoc     = null;
        Map<String, Object> bestAttrs = null;
        double bestCombined = -1.0, bestCosine = 0.0, bestF1 = Double.NaN, bestF2 = Double.NaN;
        boolean bestMatchesDistinctive = false;

        WebElement secondElement = null;
        String     secondDoc     = null;
        Map<String, Object> secondAttrs = null;
        double secondBestCombined = -1.0, secondCosine = 0.0, secondF1 = Double.NaN, secondF2 = Double.NaN;
        boolean secondMatchesDistinctive = false;

        int poolScored = 0;
        int resolverScored = 0;
        record FullScanScored(int poolIdx, Map<String, Object> attrs, String doc, double s1, double cos, double fused, WebElement el) {}
        if (Boolean.getBoolean("ai.score.trace")) System.err.println("[SCORE-TRACE] loc=" + brokenLocator + " | path=fullscan");
        List<FullScanScored> fullScanScored = new ArrayList<>();

        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            boolean docCacheOff = !ElementVectorCache.isDocCacheEnabled();
            ElementVectorCache vecCache = ElementVectorCache.getInstance();
            java.util.Map<String, float[]> callDocEmbeds = docCacheOff ? new java.util.HashMap<>() : null;

            // Pre-batch embedding for uncached candidate slots
            List<String> uncachedDocs = new ArrayList<>();
            // each slot's document is built once here and reused by the scoring loop below (was built twice; on the
            // no-JavaScript path every build is a series of live attribute reads)
            java.util.IdentityHashMap<CandidateSlot, String> docBySlot = new java.util.IdentityHashMap<>();
            int preCount = 0;
            int preResolverCount = 0;
            for (CandidateSlot slot : slots) {
                if (slot.isResolver && preResolverCount >= maxResolverCandidates) continue;
                if (!slot.isResolver && preCount >= maxCandidates) break;
                if (slot.isResolver) preResolverCount++; else preCount++;
                String doc = (slot.attrs != null) ? buildElementDocument(slot.attrs, slot.el) : buildElementDocument(slot.el);
                docBySlot.put(slot, doc);
                if (doc.isBlank()) continue;
                boolean hit = docCacheOff
                        ? callDocEmbeds.containsKey(doc)
                        : (vecCache.getByDoc(MODEL_VERSION + "|" + doc) != null);
                if (!hit) {
                    uncachedDocs.add(doc);
                    if (docCacheOff) callDocEmbeds.put(doc, null);
                }
            }
            if (!uncachedDocs.isEmpty()) {
                List<float[]> batchEmbeds = embedBatch(uncachedDocs, false);
                for (int k = 0; k < uncachedDocs.size() && k < batchEmbeds.size(); k++) {
                    float[] vec = batchEmbeds.get(k);
                    String doc = uncachedDocs.get(k);
                    if (vec != null) {
                        if (docCacheOff) {
                            callDocEmbeds.put(doc, vec);
                        } else if (!doc.isBlank()) {
                            vecCache.putByDoc(MODEL_VERSION + "|" + doc, vec);
                        }
                    }
                }
            }

            for (CandidateSlot slot : slots) {
                if (slot.isResolver && resolverScored >= maxResolverCandidates) continue;
                if (!slot.isResolver && poolScored    >= maxCandidates)         break;
                try {
                    Map<String, Object> attrs = slot.attrs;
                    WebElement candidate = slot.el;
                    if (attrs == null && !candidate.isDisplayed()) continue;
                    if (slot.isResolver) resolverScored++; else poolScored++;
                    String  doc       = docBySlot.containsKey(slot) ? docBySlot.get(slot)
                                      : (attrs != null) ? buildElementDocument(attrs, candidate)
                                                        : buildElementDocument(candidate);
                    if (doc.isBlank()) continue;
                    float[] docVector = docCacheOff
                            ? callDocEmbeds.get(doc)
                            : vecCache.getByDoc(MODEL_VERSION + "|" + doc);
                    if (docVector == null) {
                        docVector = embedWithMaxLen(doc, false, MAX_SEQ_LEN);
                        if (docVector != null) {
                            if (docCacheOff) {
                                callDocEmbeds.put(doc, docVector);
                            } else {
                                vecCache.putByDoc(MODEL_VERSION + "|" + doc, docVector);
                            }
                        }
                    }
                    if (docVector == null) continue;

                    boolean semanticOnly = AIConfigLoader.isSemanticOnlyScoring();
                    double cosine = dotProduct(queryVector, docVector);
                    double f1     = semanticOnly ? Double.NaN : ((attrs != null) ? baselineProximity(baseline, attrs)
                                                    : baselineProximity(baseline, candidate));
                    double f2     = semanticOnly ? Double.NaN : slot.f2pre;
                    double combined = semanticOnly ? cosine : fuseConfidence(f2, cosine);
                    if (!semanticOnly && !Double.isNaN(f1) && f1 > 0.5) {
                        combined = Math.min(1.0, combined + (f1 - 0.5) * 0.08);
                    }
                    double f1Val = Double.isNaN(f1) ? 0.0 : f1;
                    if (!semanticOnly && baseline != null && attrs != null && f1Val < 0.70
                            && ((ElementFingerprint.hasNumericIdentifierContradiction(baseline, attrs)
                                    && !ElementFingerprint.isDynamicCountWithStrongIdAndHrefMatch(baseline, attrs))
                            || ElementFingerprint.isRecycledAutoIdContradiction(baseline, attrs))) {
                        combined = Math.max(0.0, combined - 0.35);
                    }
                    int slotPoolIdx = (attrs != null && attrs.get("_poolIdx") instanceof Number n) ? n.intValue() : -1;
                    fullScanScored.add(new FullScanScored(
                            slotPoolIdx,
                            attrs,
                            doc != null ? doc : describeCached(attrs, candidate),
                            Double.isNaN(f1) ? 0.0 : f1,
                            cosine,
                            combined,
                            candidate));

                    boolean matches = slot.matchesDistinctive;
                    if (bestElement == null || combined > bestCombined
                            || (Math.abs(combined - bestCombined) < 1e-6 && f1 > bestF1)) {
                        if (bestElement != null) {
                            secondElement = bestElement;
                            secondBestCombined = bestCombined;
                            secondCosine = bestCosine;
                            secondF1 = bestF1;
                            secondF2 = bestF2;
                            secondDoc = bestDoc;
                            secondAttrs = bestAttrs;
                            secondMatchesDistinctive = bestMatchesDistinctive;
                        }
                        bestElement = candidate; bestCombined = combined; bestCosine = cosine;
                        bestF1 = f1; bestF2 = f2; bestDoc = doc; bestAttrs = attrs;
                        bestMatchesDistinctive = matches;
                    } else if (combined > secondBestCombined) {
                        secondElement = candidate;
                        secondBestCombined = combined;
                        secondCosine = cosine;
                        secondF1 = f1;
                        secondF2 = f2;
                        secondDoc = doc;
                        secondAttrs = attrs;
                        secondMatchesDistinctive = matches;
                    }

                    if (combined >= EARLY_EXIT_COMBINED && cosine >= COSINE_CORROBORATION_FLOOR) break;
                } catch (Exception ignored) {}
            }
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }

        // ---- learned ranker (ai.fusion.mode=lgbm|logistic): same shared decision as the shortlist path; linear mode never enters this block ----
        final boolean parametricFull = ParametricFusion.activeForcedRanking();
        if (baseline != null && !fullScanScored.isEmpty() && (parametricFull || Ellithium.core.ai.fusion.FusionRuntime.active())) {
            List<Ellithium.core.ai.fusion.FusionDecision.Cand> fusionPool = new ArrayList<>();
            List<FullScanScored> fusionIdx = new ArrayList<>();
            for (FullScanScored fs : fullScanScored) {
                if (fs.attrs() == null) continue;
                fusionPool.add(new Ellithium.core.ai.fusion.FusionDecision.Cand(fs.poolIdx(), fs.attrs(), fs.cos()));
                fusionIdx.add(fs);
            }
            Ellithium.core.ai.fusion.FusionDecision.Result fr = fusionPool.isEmpty() ? null
                    : (parametricFull ? ParametricFusion.decide(baseline, fusionPool) : Ellithium.core.ai.fusion.FusionDecision.decide(baseline, fusionPool));
            if (fr != null) {
                String fusionMode = AIConfigLoader.getFusionMode();
                FullScanScored w = fusionIdx.get(fr.index());
                if (fr.accepted() && w.el() != null) {
                    WebElement fusionEl = ensureLive(driver, w.el(), w.attrs());
                    if (fusionEl != null) {
                        fusionEl = Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(fusionEl, actionType, driver);
                        Reporter.log(String.format("[TIER 2 - Fusion %s] full-scan ranker winner accepted (p=%.3f, second=%.3f)", fusionMode, fr.p(), fr.pSecond()), LogLevel.INFO_GREEN);
                        HealingTelemetryStore.record(2, brokenLocator.toString(), w.doc(), fr.p(), true, query, category, "full-scan-fusion-" + fusionMode);
                        return HealOutcome.of(fusionEl, fr.p(), 2);
                    }
                }
                if (hints != null) {
                    fullScanScored.sort((a, b) -> Double.compare(b.fused(), a.fused()));
                    populateTier2TopCandidates(baseline, hints, fullScanScored, FullScanScored::poolIdx,
                            fs -> (fs.attrs() != null) ? fs.attrs() : (fs.doc() != null ? java.util.Map.of("text", fs.doc()) : java.util.Map.of()),
                            FullScanScored::s1, FullScanScored::cos, FullScanScored::fused);
                }
                Reporter.log(String.format("[TIER 2 - Fusion %s] full scan abstaining (p=%.3f, second=%.3f)", fusionMode, fr.p(), fr.pSecond()), LogLevel.DEBUG);
                HealingTelemetryStore.record(2, brokenLocator.toString(), w.doc(), fr.p(), false, query, category, "full-scan-fusion-" + fusionMode);
                return null;
            }
        }

        if (bestElement == null) {
            Reporter.log("[TIER 2] no candidate scored (" + poolScored + " pool + " + resolverScored
                    + " resolver candidates attempted) — every embed failed or was filtered out",
                    LogLevel.DEBUG);
            HealingTelemetryStore.record(2, brokenLocator.toString(), null, 0.0, false, query, category, "full-scan");
            return null;
        }
        if (bestDoc == null) bestDoc = describeCached(bestAttrs, bestElement);

        // Verify winner is still live; the DOM may have re-rendered between batch-read and now.
        bestElement = ensureLive(driver, bestElement, bestAttrs);
        if (bestElement == null) {
            Reporter.log("[TIER 2] winner went stale before commit — " + bestDoc, LogLevel.DEBUG);
            HealingTelemetryStore.record(2, brokenLocator.toString(), bestDoc, bestCombined, false, query, category, "full-scan");
            return null;
        }

        double ambiguityMargin = AIConfigLoader.getAmbiguityMargin();
        if (secondElement != null && (bestCombined - secondBestCombined) < ambiguityMargin) {
            if (!bestMatchesDistinctive && secondMatchesDistinctive) {
                Reporter.log(String.format(
                        "[TIER 2 - TieBreak] Ambiguity margin (%.3f < %.3f) resolved in favor of distinctive keyword match: %s",
                        (bestCombined - secondBestCombined), ambiguityMargin, secondDoc), LogLevel.INFO_YELLOW);
                WebElement prevBestEl = bestElement;
                double prevBestCombined = bestCombined;
                double prevBestCosine = bestCosine;
                double prevBestF1 = bestF1;
                double prevBestF2 = bestF2;
                String prevBestDoc = bestDoc;
                Map<String, Object> prevBestAttrs = bestAttrs;

                bestElement = secondElement;
                bestCosine = secondCosine;
                bestF1 = secondF1;
                bestF2 = 1.0; // Award f2 bonus for distinctive keyword match
                bestCombined = fuseConfidence(bestF2, bestCosine);
                if (!Double.isNaN(bestF1) && bestF1 > 0.5) {
                    bestCombined = Math.min(1.0, bestCombined + (bestF1 - 0.5) * 0.08);
                }
                bestDoc = secondDoc;
                bestAttrs = secondAttrs;
                bestMatchesDistinctive = true;

                secondElement = prevBestEl;
                secondBestCombined = prevBestCombined;
                secondCosine = prevBestCosine;
                secondF1 = prevBestF1;
                secondF2 = prevBestF2;
                secondDoc = prevBestDoc;
                secondAttrs = prevBestAttrs;
                secondMatchesDistinctive = false;
            } else if (bestMatchesDistinctive && !secondMatchesDistinctive) {
                Reporter.log(String.format(
                        "[TIER 2 - TieBreak] Ambiguity margin (%.3f < %.3f) confirmed Top 1 via distinctive keyword match",
                        (bestCombined - secondBestCombined), ambiguityMargin), LogLevel.DEBUG);
                if (Double.isNaN(bestF2) || bestF2 < 1.0) {
                    bestF2 = 1.0;
                    bestCombined = fuseConfidence(bestF2, bestCosine);
                    if (!Double.isNaN(bestF1) && bestF1 > 0.5) {
                        bestCombined = Math.min(1.0, bestCombined + (bestF1 - 0.5) * 0.08);
                    }
                }
            } else if (bestMatchesDistinctive && secondMatchesDistinctive) {
                Reporter.log(String.format(
                        "[TIER 2 - TieBreak] Ambiguity margin (%.3f < %.3f) confirmed Top 1 as both match distinctive keyword",
                        (bestCombined - secondBestCombined), ambiguityMargin), LogLevel.DEBUG);
            } else {
                double f1Diff = (Double.isNaN(bestF1) ? 0.0 : bestF1) - (Double.isNaN(secondF1) ? 0.0 : secondF1);
                if (f1Diff < -0.05) {
                    WebElement prevBestEl = bestElement;
                    double prevBestCombined = bestCombined;
                    double prevBestCosine = bestCosine;
                    double prevBestF1 = bestF1;
                    double prevBestF2 = bestF2;
                    String prevBestDoc = bestDoc;
                    Map<String, Object> prevBestAttrs = bestAttrs;

                    bestElement = secondElement;
                    bestCombined = secondBestCombined;
                    bestCosine = secondCosine;
                    bestF1 = secondF1;
                    bestF2 = secondF2;
                    bestDoc = secondDoc;
                    bestAttrs = secondAttrs;

                    secondElement = prevBestEl;
                    secondBestCombined = prevBestCombined;
                    secondCosine = prevBestCosine;
                    secondF1 = prevBestF1;
                    secondF2 = prevBestF2;
                    secondDoc = prevBestDoc;
                    secondAttrs = prevBestAttrs;
                } else if (f1Diff > 0.05) {
                    // Top 1 confirmed by baseline proximity
                } else {
                    if (hints != null && !fullScanScored.isEmpty()) {
                        fullScanScored.sort((a, b) -> Double.compare(b.fused(), a.fused()));
                        populateTier2TopCandidates(
                                baseline,
                                hints,
                                fullScanScored,
                                FullScanScored::poolIdx,
                                fs -> (fs.attrs() != null) ? fs.attrs()
                                        : (fs.doc() != null ? java.util.Map.of("text", fs.doc()) : java.util.Map.of()),
                                FullScanScored::s1,
                                FullScanScored::cos,
                                FullScanScored::fused);
                    }
                    Reporter.log(String.format(
                            "[TIER 2] Ambiguous candidates within margin %.3f with no distinctive keyword or baseline tie-breaker — abstaining",
                            ambiguityMargin), LogLevel.WARN);
                    HealingTelemetryStore.record(2, brokenLocator.toString(), bestDoc, bestCombined, false, query, category, "full-scan-ambiguous");
                    return null;
                }
            }
        }

        double margin = (secondBestCombined >= 0.0) ? Math.max(0.0, bestCombined - secondBestCombined) : bestCombined;
        double relief = Math.min(Math.max(0.0, margin), MAX_MARGIN_RELIEF);
        GateResult gate = decideGate(bestCombined, threshold - relief, bestF2,
                true, bestCosine);
        if (gate.accept) {
            // same contract as the shortlist: the linear gate decided to heal; the parametric ranker may only pick another candidate that
            // clears the same absolute floor
            if (baseline != null && !fullScanScored.isEmpty() && ParametricFusion.activeRanking()) {
                List<Ellithium.core.ai.fusion.FusionDecision.Cand> rankPool = new ArrayList<>();
                List<FullScanScored> rankIdx = new ArrayList<>();
                for (FullScanScored fs : fullScanScored) {
                    if (fs.attrs() == null || fs.el() == null) continue;
                    rankPool.add(new Ellithium.core.ai.fusion.FusionDecision.Cand(fs.poolIdx(), fs.attrs(), fs.cos()));
                    rankIdx.add(fs);
                }
                Ellithium.core.ai.fusion.FusionDecision.Result pr = rankPool.isEmpty() ? null : ParametricFusion.decide(baseline, rankPool);
                if (pr != null) {
                    FullScanScored pw = rankIdx.get(pr.index());
                    if (pw.el() != bestElement && pw.fused() >= threshold - relief) {
                        WebElement live = ensureLive(driver, pw.el(), pw.attrs());
                        if (live != null) { bestElement = live; bestDoc = pw.doc(); bestCosine = pw.cos(); }
                    }
                }
            }
            bestElement = Ellithium.core.ai.dom.InteractiveElements.bridgeLabelControl(bestElement, actionType, driver);
            Reporter.log(String.format("[TIER 2] healed via %s (combined=%.3f f2=%.2f f3=%.3f)",
                    gate.via, gate.score, bestF2, bestCosine), LogLevel.INFO_GREEN);
            HealingTelemetryStore.record(2, brokenLocator.toString(), bestDoc, gate.score, true, query, category, "full-scan");
            return HealOutcome.of(bestElement, gate.score, 2);
        }
        if (hints != null && !fullScanScored.isEmpty()) {
            fullScanScored.sort((a, b) -> Double.compare(b.fused(), a.fused()));
            populateTier2TopCandidates(
                    baseline,
                    hints,
                    fullScanScored,
                    FullScanScored::poolIdx,
                    fs -> (fs.attrs() != null) ? fs.attrs()
                            : (fs.doc() != null ? java.util.Map.of("text", fs.doc()) : java.util.Map.of()),
                    FullScanScored::s1,
                    FullScanScored::cos,
                    FullScanScored::fused);
        }
        Reporter.log(String.format("[TIER 2] no heal — combined=%.3f < threshold=%.3f", bestCombined, threshold), LogLevel.DEBUG);
        HealingTelemetryStore.record(2, brokenLocator.toString(), bestDoc, bestCombined, false, query, category, "full-scan");
        return null;
    }

    // DOM mutation detection — generation counter approach.
    //
    // The JS side stores a monotonically incrementing integer (__ellHealGen) on window.
    /**
     * Identifying description for a candidate whose document vector came from the cache (the doc
     * string was never rebuilt): tag/id/text from the batched attrs, or the element's reconstructed
     * locator — so telemetry always records WHICH element healed, never an opaque cache marker.
     */
    private static String describeCached(Map<String, Object> attrs, WebElement el) {
        try {
            if (attrs != null) {
                StringBuilder sb = new StringBuilder("(cached)");
                Object tag = attrs.get("tag");
                Object id = attrs.get("id");
                Object text = attrs.get("text");
                if (tag != null) sb.append(" ").append(tag);
                if (id != null && !id.toString().isBlank()) sb.append(" id=").append(id);
                if (text != null && !text.toString().isBlank()) {
                    String t = text.toString();
                    sb.append(" text=").append(t, 0, Math.min(40, t.length()));
                }
                return sb.toString();
            }
            By reconstructed = ElementFingerprint.reconstructLocator(el);
            return reconstructed != null ? "(cached) " + reconstructed : "(cached, no attrs)";
        } catch (Exception e) {
            return "(vector-cache hit)";
        }
    }

    private static double maxScore(double a, double b) {
        if (Double.isNaN(a)) return b;
        if (Double.isNaN(b)) return a;
        return Math.max(a, b);
    }

    private static final double SIGNAL_AGREEMENT = 0.35;

    /** Every term of the shortlist fusion for ONE candidate, plus which penalty fired. Pure: no driver, no I/O, no state. */
    record FusionTerms(double cosineWithF2, double baseFused, double landmarkBonus, double rareBonus, double softTagBonus, double consensusBonus,
                       double tieCtxBonus, boolean contradicted, boolean numericContradicted, boolean autoIdContradicted, boolean gridAnchorContradicted,
                       boolean leadingTextContradicted, boolean opposingForm, boolean opposingLandmark) {
        /** baseFused (after penalties) + every bonus except the tie-context bonus, which the caller applies only to near-ties. */
        double coreFused() { return baseFused + landmarkBonus + rareBonus + softTagBonus + consensusBonus; }
    }

    /**
     * The shortlist scorer's per-candidate fusion: f2 is folded into the cosine by {@link #fuseConfidence}, mixed with s1 by alpha, then
     * contradiction / opposing-form (-0.35), opposing-landmark (-0.08) or passive-cold-click (-0.25) penalties, else landmark (+0.05),
     * same-tag (+0.015), label-consensus (+0.07), rare/semantic-class (<= +0.06) bonuses and the neighbour/idxpath tie-context bonus (<= +0.06).
     */
    static FusionTerms fusionTerms(ElementFingerprint baseline, Map<String, Object> attrs, double cosine, double s1, double f2, double alpha,
                                   boolean semanticOnly, boolean hasBaseline, java.util.function.BooleanSupplier passiveColdClick) {
        double cosineWithF2 = fuseConfidence(f2, cosine);
        double baseFused = (1.0 - alpha) * cosineWithF2 + (alpha * s1);

        boolean autoIdContradicted = !semanticOnly && (baseline != null && attrs != null && s1 < 0.70)
                && ElementFingerprint.isRecycledAutoIdContradiction(baseline, attrs);
        boolean numericContradicted = !semanticOnly && (baseline != null && attrs != null && s1 < 0.70)
                && ElementFingerprint.hasNumericIdentifierContradiction(baseline, attrs)
                && !ElementFingerprint.isDynamicCountWithStrongIdAndHrefMatch(baseline, attrs);
        boolean textContradicted = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.hasVisibleTextContradiction(baseline, attrs);
        boolean leadingTextContradicted = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.hasLeadingPrimaryTokenContradiction(baseline.getText(), strOf(attrs.get("text")));
        boolean gridAnchorContradicted = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.hasGridAnchorContradiction(baseline, attrs);
        boolean contradicted = numericContradicted || autoIdContradicted || gridAnchorContradicted || leadingTextContradicted;
        boolean opposingForm = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.hasOpposingFormId(baseline, attrs);
        boolean opposingLandmark = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.isOpposingSemanticLandmark(
                        baseline.effectiveLandmark(), strOf(attrs.get("landmark")));
        boolean siblingIdConflict = !semanticOnly && (baseline != null && attrs != null)
                && ElementFingerprint.hasSiblingVariantSuffixConflict(
                        baseline.getId(), strOf(attrs.get("id")));

        double landmarkBonus = 0.0;
        double rareBonus = 0.0;
        double softTagBonus = 0.0;
        double consensusBonus = 0.0;
        double tieCtxBonus = 0.0;

        if (contradicted || opposingForm) {
            baseFused = Math.max(0.0, baseFused - 0.35);
        } else if (opposingLandmark) {
            baseFused = Math.max(0.0, baseFused - 0.08);
        } else if (passiveColdClick.getAsBoolean()) {
            baseFused = Math.max(0.0, baseFused - 0.25);
        } else if (!semanticOnly && baseline != null && attrs != null) {
            String blm = baseline.effectiveLandmark();
            String clm = strOf(attrs.get("landmark"));
            if (!siblingIdConflict && blm != null && !blm.isBlank() && clm != null && blm.equalsIgnoreCase(clm)) {
                landmarkBonus = 0.05;
            }
            String bTag = baseline.getTagName();
            String cTag = strOf(attrs.get("tag"));
            if (bTag != null && !bTag.isBlank() && cTag != null && bTag.equalsIgnoreCase(cTag)) {
                softTagBonus = 0.015;
            }
            String bTxt = baseline.getText();
            String cTxt = strOf(attrs.get("text"));
            String bLbl = !isBlankStr(bTxt) ? bTxt : (isBlankStr(cTxt) ? baseline.getAlt() : null);
            String cLbl = !isBlankStr(cTxt) ? cTxt : (isBlankStr(bTxt) ? strOf(attrs.get("alt")) : null);
            if (!siblingIdConflict && bLbl != null && bLbl.trim().length() >= 3
                    && cLbl != null && cLbl.trim().length() >= 3
                    && ElementFingerprint.textsEqualNormalizedIgnoreCase(bLbl, cLbl)) {
                consensusBonus = 0.07;
            }
            boolean zeroTextPair = ElementFingerprint.hasZeroTextSimilarityOnLabeledPair(baseline, attrs);
            if (!textContradicted && !siblingIdConflict && !zeroTextPair) {
                boolean baseTextless = (baseline.getText() == null || baseline.getText().isBlank())
                        && (baseline.getAriaLabel() == null || baseline.getAriaLabel().isBlank())
                        && (baseline.getPlaceholder() == null || baseline.getPlaceholder().isBlank());
                boolean candTextless = isBlankStr(strOf(attrs.get("text")))
                        && isBlankStr(strOf(attrs.get("aria-label")))
                        && isBlankStr(strOf(attrs.get("placeholder")));
                String cRare = strOf(attrs.get("rare_classes"));
                String bCls = (baseline.getRareClasses() != null && !baseline.getRareClasses().isBlank())
                        ? baseline.getRareClasses() : baseline.getClassName();
                if (baseTextless && candTextless && cRare != null && !cRare.isBlank()) {
                    if (bCls != null && !bCls.isBlank()) {
                        double rj = ElementFingerprint.wordSetJaccard(bCls, cRare);
                        if (rj > 0.0) rareBonus = 0.035 * Math.min(1.0, rj * 2.0);
                    }
                }
                if (rareBonus == 0.0) {
                    String cCls = (cRare != null && !cRare.isBlank()) ? cRare : strOf(attrs.get("class"));
                    double semJac = ElementFingerprint.semanticClassJaccard(bCls, cCls);
                    if (semJac >= 0.40) rareBonus = Math.min(0.06, 0.06 * semJac);
                }
                // Icon identity of a textless control folds into the same rare-evidence term (positive-only; absent baseline tokens = no-op)
                String bIcon = baseline.getIconSig();
                if (bIcon != null && !bIcon.isBlank() && rareBonus < ICON_SIG_BONUS
                        && isBlankStr(baseline.getText()) && isBlankStr(strOf(attrs.get("text")))
                        && iconSignaturesShare(bIcon, strOf(attrs.get("icon-sig")))) {
                    rareBonus = ICON_SIG_BONUS;
                }
            }
            if (!textContradicted && (!zeroTextPair || cosine >= 0.65)) {
                String bNt = baseline.getNeighborText();
                String cNt = strOf(attrs.get("neighbor_text"));
                if (cNt == null) cNt = strOf(attrs.get("neighborText"));
                if (bNt != null && !bNt.isBlank() && cNt != null && !cNt.isBlank()) {
                    tieCtxBonus += 0.03 * ElementFingerprint.wordSetJaccard(bNt, cNt);
                }
                String bXp = baseline.getIdXPath();
                String cXp = strOf(attrs.get("idxpath"));
                if (cXp == null) cXp = strOf(attrs.get("idXPath"));
                if (bXp != null && !bXp.isBlank() && cXp != null && !cXp.isBlank()) {
                    String n1 = ElementFingerprint.normalizeIdXPath(bXp);
                    String n2 = ElementFingerprint.normalizeIdXPath(cXp);
                    tieCtxBonus += 0.03 * (n1.equals(n2) ? 1.0 : ElementFingerprint.xpathSegmentOverlap(n1, n2));
                }
            }
        }


        return new FusionTerms(cosineWithF2, baseFused, landmarkBonus, rareBonus, softTagBonus, consensusBonus, tieCtxBonus, contradicted,
                numericContradicted, autoIdContradicted, gridAnchorContradicted, leadingTextContradicted, opposingForm, opposingLandmark);
    }

    /** Rare-evidence credit for a shared icon identity: the full rare-class scale (fusion term RARE = 1.0). */
    private static final double ICON_SIG_BONUS = 0.06;

    /**
     * True when two icon signatures (space-separated {@code sprite:}/{@code iconcls:}/{@code img:}/{@code svgpath:} tokens, see
     * CandidateAttributeBatcher {@code getIconSig}) share at least one identity. Named tokens match on their name regardless of source
     * (an icon-font class migrated to a sprite keeps its name); svg path hashes match only other path hashes. Null/blank never matches.
     */
    static boolean iconSignaturesShare(String baseSig, String candSig) {
        if (baseSig == null || candSig == null || baseSig.isBlank() || candSig.isBlank()) return false;
        java.util.Set<String> b = iconKeys(baseSig);
        if (b.isEmpty()) return false;
        for (String k : iconKeys(candSig)) if (b.contains(k)) return true;
        return false;
    }

    private static java.util.Set<String> iconKeys(String sig) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String t : sig.trim().split("\\s+")) {
            int c = t.indexOf(':');
            if (c <= 0 || c == t.length() - 1) continue;
            String kind = t.substring(0, c).toLowerCase(java.util.Locale.ROOT), name = t.substring(c + 1).toLowerCase(java.util.Locale.ROOT);
            switch (kind) {
                case "sprite", "iconcls", "img" -> keys.add("n:" + name);
                case "svgpath" -> keys.add("p:" + name);
                default -> { }
            }
        }
        return keys;
    }

    /**
     * Fuses the resolver/strategy signal (f2) and the model cosine (f3) into one confidence.
     * f3 is the primary signal — it is calibrated and semantically grounded. f2 (strategy heuristic)
     * adds a proportional bonus over the remaining headroom to 1.0, capped by SIGNAL_AGREEMENT so
     * f2 can never dominate. Max f2 boost = SIGNAL_AGREEMENT * (1 - f3): shrinks as f3 rises.
     * Hard cosine floor: f3 below GATE_RESCUE_COSINE_FLOOR returns f3 unchanged — wrong-type
     * attribute matches cannot override a disagreeing model regardless of how high f2 is.
     */
    static double fuseConfidence(double f2, double f3) {
        if (Double.isNaN(f2)) return f3;
        if (f3 < GATE_RESCUE_COSINE_FLOOR && f2 > f3) return f3;
        return Math.min(1.0, f3 + (1.0 - f3) * f2 * SIGNAL_AGREEMENT);
    }

    static List<WebElement> mergeCandidates(List<WebElement> resolverElements, List<WebElement> poolElements) {
        java.util.LinkedHashSet<WebElement> ordered = new java.util.LinkedHashSet<>();
        if (resolverElements != null) ordered.addAll(resolverElements);
        if (poolElements != null) ordered.addAll(poolElements);
        return new ArrayList<>(ordered);
    }

    static final class GateResult {
        final boolean accept; final double score; final String via;
        GateResult(boolean accept, double score, String via) {
            this.accept = accept; this.score = score; this.via = via;
        }
    }

    // ───────────── cold-start decisions (pure; with no ColdIntent they reduce exactly to the warm expressions) ─────────────

    /** False for a second copy of an element already seen (same non-blank idxpath); candidates without a path are always kept. */
    static boolean firstOfPath(java.util.Set<String> seen, Map<String, Object> attrs) {
        Object path = attrs == null ? null : attrs.get("idxpath");
        return !(path instanceof String ps) || ps.isBlank() || seen.add(ps);
    }

    /**
     * Rank increase from the strategy rescue at cold start: name evidence (f2 at least the strategy minimum) and the bi-encoder (cosine at
     * least the rescue floor) agree, for a locator that names its target and a candidate that is not a sibling: rank becomes (f2 + cos) / 2.
     */
    static double coldRescueDelta(ColdIntent intent, double f2, double cos, double rankFused, Map<String, Object> attrs) {
        if (intent == null || intent.locatorInformativeness() < 0.5 || Double.isNaN(f2) || Double.isNaN(cos) || Double.isNaN(rankFused)) return 0.0;
        if (f2 < GATE_STRATEGY_MIN || cos < GATE_RESCUE_COSINE_FLOOR || intent.siblingSwap(attrs)) return 0.0;
        return Math.max(0.0, (f2 + cos) / 2.0 - rankFused);
    }

    /**
     * Cold-start operating point: the fused score and margin a heal without a baseline needs, the Neyman-Pearson choice on cold training
     * data (max correct - 3 x wrong with at most 10 % over-heals on absent targets). A floor: a stricter configured threshold or margin
     * applies as configured, a looser one never makes the cold gate looser.
     */
    static final double COLD_MIN_SCORE = 0.80, COLD_MIN_MARGIN = 0.06;

    /** Cap on page-scan candidates added to the cold pool (the full scan's own cap applies first). */
    private static final int COLD_SCAN_CAP = 150;

    /**
     * Page-scan candidates for a cold heal, in priority order (strategy hits of the locator and field name first, then the action's
     * priority pool), each with the strategy weight of the resolver hit that found it (0 for a pool-only candidate).
     */
    static Map<WebElement, Double> coldScanCandidates(WebDriver driver, String actionType, String fieldName, String locatorValue) {
        Map<WebElement, Double> out = new java.util.LinkedHashMap<>();
        try {
            List<WebElement> resolverEls = new ArrayList<>();
            for (Ellithium.core.ai.models.SemanticHit hit : SemanticLocatorResolver.findSemanticHits(
                    driver, null, fieldName, actionType, locatorValue, null)) {
                resolverEls.add(hit.element);
                out.merge(hit.element, hit.tierWeight, Math::max);
            }
            for (WebElement el : mergeCandidates(resolverEls, collectCandidates(driver, null, actionType))) {
                if (out.size() >= COLD_SCAN_CAP && !out.containsKey(el)) break;
                out.putIfAbsent(el, 0.0);
            }
            return out;
        } catch (RuntimeException e) {
            return out;
        }
    }

    /**
     * Shortlist acceptance: the gate's own decision, except at cold start for a locator with no identity and no call-site context, a
     * first-ranked candidate that is a sibling of the missing target (billing -> shipping: whatever its score), or a typing action whose
     * first-ranked field is disabled (abstain rather than move the text to a sibling).
     */
    static boolean coldAccept(ColdIntent intent, Map<String, Object> top1Attrs, boolean gateDecision) {
        if (intent == null) return gateDecision;
        if (!intent.informative() || intent.typingBlocked(top1Attrs) || intent.siblingSwap(top1Attrs)) return false;
        return gateDecision;
    }

    static final double GATE_STRATEGY_MIN       = 0.75;
    static final double GATE_RESCUE_COSINE_FLOOR = 0.50;
    private static final double MAX_MARGIN_RELIEF        = 0.20;

    /** "v2" (default) or "v3" via -Dai.model.version; part of every doc-cache key, so v2 and v3 vectors never mix. */
    static final String MODEL_VERSION = AIConfigLoader.getModelVersion();

    /**
     * Accept decision (pure, unit-testable). Path A: the fused combined score clears the calibrated
     * threshold. Path B (strategy-rescue): a gold-tier match (f2 ≥ {@link #GATE_STRATEGY_MIN}: exact
     * data-testid / AppiumBy / cross-validated mutation) corroborated by the local model cosine
     * (f3 ≥ {@link #GATE_RESCUE_COSINE_FLOOR}) —
     * two genuinely independent signals (algorithmic strategy vs. learned embedding) so the heal is
     * trusted even when combined hasn't cleared the threshold. Using cosine as the second gate instead
     * of the baseline fingerprint means cold-start elements (no stored baseline) can still be rescued,
     * and avoids the correlated-id-read-twice issue that occurs when f1 and f2 both key off the same
     * attribute. Path-B confidence = mean(f2, f3).
     */
    static GateResult decideGate(double combined, double threshold, double f2,
                                 boolean rescueEnabled, double f3) {
        double rescueScore = (rescueEnabled && f2 >= GATE_STRATEGY_MIN && f3 >= GATE_RESCUE_COSINE_FLOOR)
                ? (f2 + f3) / 2.0 : -1.0;
        if (combined >= threshold || rescueScore >= 0.0) {
            if (rescueScore > combined) {
                return new GateResult(true, rescueScore, "strategy-rescue");
            } else {
                return new GateResult(true, combined, "ensemble");
            }
        }
        return new GateResult(false, combined, "none");
    }

    /**
     * Collects candidate elements for ALL actions from one inclusive, priority-ordered list.
     * Nothing is excluded by tag/category — the baseline is used only for SCORING (tiebreak), never
     * to filter out elements, so an element that changed tag/structure is still reachable. Dedup by
     * element preserves priority order; the per-attempt cap (in the scoring loop) bounds the cost.
     */
    private static final int MOBILE_NATIVE_HARD_LIMIT = 50;

    private static final String[] APPIUM_NATIVE_SELECTORS = {
            "//*[@clickable='true']",
            "//*[@focusable='true' or @focused='true']",
            "//*[@text and string-length(@text) > 0]",
            "//*[@content-desc and string-length(@content-desc) > 0]",
            "//*[@resource-id and string-length(@resource-id) > 0]"
    };

    private static final String PRIORITY_COLLECT_SCRIPT =
            "var sels=arguments[0],lim=arguments[1],seen=new Set(),out=[];"
            + "for(var i=0;i<sels.length&&out.length<lim;i++){"
            + " var els=document.querySelectorAll(sels[i]);"
            + " for(var j=0;j<els.length&&out.length<lim;j++)"
            + "  if(!seen.has(els[j])){seen.add(els[j]);out.push(els[j]);}"
            + "} return out;";

    private static List<WebElement> collectCandidates(WebDriver driver,
                                                       ElementFingerprint baseline,
                                                       String actionType) {
        DriverProfile profile = DriverProfile.detect(driver);
        if (profile == DriverProfile.MOBILE_NATIVE) {
            return collectAppiumNativeCandidates(driver);
        }
        int hardLimit = AIConfigLoader.getOnnxHardCandidateLimit();
        java.util.LinkedHashSet<WebElement> seen = new java.util.LinkedHashSet<>();

        if (driver instanceof org.openqa.selenium.JavascriptExecutor js) {
            try {
                Object res = js.executeScript(PRIORITY_COLLECT_SCRIPT, CANDIDATE_SELECTORS, hardLimit);
                if (res instanceof List<?> rows) {
                    for (Object o : rows) if (o instanceof WebElement w) seen.add(w);
                }
            } catch (Exception ignored) {}
        }
        if (seen.isEmpty()) {
            outer:
            for (String selector : CANDIDATE_SELECTORS) {
                try {
                    for (WebElement el : driver.findElements(By.cssSelector(selector))) {
                        seen.add(el);
                        if (seen.size() >= hardLimit) break outer;
                    }
                } catch (Exception ignored) {}
            }
        }
        if (seen.size() < hardLimit) {
            seen.addAll(collectShadowDomCandidates(driver, hardLimit - seen.size()));
        }
        return new ArrayList<>(seen);
    }

    private static List<WebElement> collectShadowDomCandidates(WebDriver driver, int limit) {
        if (!(driver instanceof org.openqa.selenium.JavascriptExecutor) || limit <= 0) return List.of();
        try {
            Object res = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(
                    "var sel=arguments[0], lim=arguments[1], out=[];"
                    + "function walk(root){"
                    + " if(out.length>=lim) return;"
                    + " var els=root.querySelectorAll(sel);"
                    + " for(var i=0;i<els.length && out.length<lim;i++) out.push(els[i]);"
                    + " var all=root.querySelectorAll('*');"
                    + " for(var j=0;j<all.length && out.length<lim;j++) if(all[j].shadowRoot) walk(all[j].shadowRoot);"
                    + "}"
                    + "walk(document); return out;",
                    SHADOW_INTERACTIVE_SELECTOR, limit);
            if (res instanceof List<?> rows) {
                List<WebElement> out = new ArrayList<>(rows.size());
                for (Object o : rows) if (o instanceof WebElement w) out.add(w);
                return out;
            }
        } catch (Exception ignored) {}
        return List.of();
    }

    private static final String SHADOW_INTERACTIVE_SELECTOR = Ellithium.core.ai.internal.ControlVocabulary.SHADOW_CANDIDATE_CSS_WITH_FORM;

    private static List<WebElement> collectAppiumNativeCandidates(WebDriver driver) {
        java.util.LinkedHashSet<WebElement> seen = new java.util.LinkedHashSet<>();
        outer:
        for (String xp : APPIUM_NATIVE_SELECTORS) {
            try {
                for (WebElement el : driver.findElements(By.xpath(xp))) {
                    seen.add(el);
                    if (seen.size() >= MOBILE_NATIVE_HARD_LIMIT) break outer;
                }
            } catch (Exception ignored) {}
        }
        return new ArrayList<>(seen);
    }

    /**
     * Fetches the unambiguous string attributes for ALL candidates in ONE executeScript round-trip.
     * Returns a list aligned by index with {@code candidates} (entries may be null); returns null when
     * the driver has no JS (Appium native) or the call fails → caller falls back to per-element reads.
     * Excludes {@code type} (Selenium default-value semantics) and text/visibility (read natively).
     */
    static List<Map<String, Object>> fetchCandidateAttributes(WebDriver driver,
                                                              List<WebElement> candidates) {
        return Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, candidates);
    }

    /**
     * Scores a single element against a baseline fingerprint using one batched JS round-trip.
     * Returns the actual similarity (floored to 0.60) when a baseline is present, or 0.65 as a
     * conservative cold-start estimate. Falls back to the live-WebElement overload only when the
     * driver has no JS (Appium native).
     */
    public static double scoreWithBatchedAttrs(Ellithium.core.ai.models.ElementFingerprint baseline,
                                               WebDriver driver,
                                               WebElement element) {
        double fallback = AIConfigLoader.getSemanticFallbackScore();
        double floor    = AIConfigLoader.getOnnxSimilarityThreshold();
        if (baseline == null) return fallback;
        List<Map<String, Object>> batch = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(
                driver, List.of(element));
        if (batch != null && !batch.isEmpty() && batch.get(0) != null) {
            return Math.max(floor, baselineProximity(baseline, batch.get(0)));
        }
        try {
            return Math.max(floor, baseline.scoreSimilarity(element));
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * Tiebreak signal for near-equal cosine scores: how well the candidate matches the stored
     * baseline fingerprint (0.0–1.0, purely coordinate-free).
     */
    private static double baselineProximity(ElementFingerprint baseline, WebElement candidate) {
        if (baseline == null) return 0.0;
        try {
            return baseline.scoreSimilarity(candidate);
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static double baselineProximity(ElementFingerprint baseline, Map<String, Object> attrs) {
        if (baseline == null) return 0.0;
        try {
            return baseline.scoreSimilarity(attrs, structuralFrom(attrs));
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static WebElement ensureLive(WebDriver driver, WebElement el, Map<String, Object> attrs) {
        try {
            el.isEnabled();
            return el;
        } catch (org.openqa.selenium.StaleElementReferenceException e) {
            WebElement refreshed = tryRefreshStale(driver, attrs);
            if (refreshed != null) Reporter.log("[LOCAL AI MODEL] healed element was stale — re-found via stable locator", LogLevel.DEBUG);
            return refreshed;
        } catch (Exception e) {
            return el;
        }
    }

    private static WebElement tryRefreshStale(WebDriver driver, Map<String, Object> attrs) {
        if (attrs == null) return null;
        String id = strOf(attrs.get("id"));
        if (id != null && !id.isBlank()) {
            try { return driver.findElement(By.id(id)); } catch (Exception ignored) {}
        }
        String testId = strOf(attrs.get("data-testid"));
        if (testId != null && !testId.isBlank()) {
            try { return driver.findElement(By.cssSelector(
                    "[data-testid='" + testId.replace("\\", "\\\\").replace("'", "\\'") + "']")); } catch (Exception ignored) {}
        }
        String name = strOf(attrs.get("name"));
        if (name != null && !name.isBlank()) {
            try { return driver.findElement(By.name(name)); } catch (Exception ignored) {}
        }
        String ariaLabel = strOf(attrs.get("aria-label"));
        if (ariaLabel != null && !ariaLabel.isBlank()) {
            try { return driver.findElement(By.cssSelector(
                    "[aria-label='" + ariaLabel.replace("\\", "\\\\").replace("'", "\\'") + "']")); } catch (Exception ignored) {}
        }
        return null;
    }

    private static ElementFingerprint.StructuralContext structuralFrom(Map<String, Object> attrs) {
        Object pt = attrs.get("parent-tag");
        if (pt == null && attrs.get("child-index") == null) return null;
        int ci = attrs.get("child-index") instanceof Number n ? n.intValue() : -1;
        return new ElementFingerprint.StructuralContext(
                pt != null ? pt.toString() : null, ci,
                strOf(attrs.get("prev-sib")), strOf(attrs.get("next-sib")));
    }

    /**
     * CLS pooling: the BGE sentence embedding is the [CLS] token's hidden state (row 0 of the
     * sequence). Cloned so the subsequent in-place L2 normalisation never mutates the ORT output
     * buffer. Attention mask is irrelevant for CLS (token 0 is always present/attended).
     */
    private static float[] clsPool(float[][] tokenEmbeddings) {
        return tokenEmbeddings[0].clone();
    }

    private static float[] l2Normalize(float[] v) {
        double norm = 0.0;
        for (float f : v) norm += (double) f * f;
        norm = Math.sqrt(norm);
        if (norm > 1e-9) for (int i = 0; i < v.length; i++) v[i] /= (float) norm;
        return v;
    }

    static double dotProduct(float[] a, float[] b) {
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) sum += (double) a[i] * b[i];
        return sum;
    }

    /**
     * Cosine similarity between two vectors (handles non-normalised input).
     * Already-normalised vectors can use dotProduct() directly.
     */
    static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 0.0;
        double dot = 0.0, normA = 0.0, normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot   += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) return 0.0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private static void initOrtSession(byte[] modelBytes) throws Exception {
        OrtNativeCache.prepare();   // before ONNX Runtime initialises: one reusable copy of its native libraries instead of one per JVM
        Class<?> envClass = Class.forName("ai.onnxruntime.OrtEnvironment");
        ortEnvironment = envClass.getMethod("getEnvironment").invoke(null);

        Class<?> optClass = Class.forName("ai.onnxruntime.OrtSession$SessionOptions");
        Object   opts     = optClass.getDeclaredConstructor().newInstance();
        capOrtThreads(optClass, opts);

        Object newSession;
        try {
            newSession = ortEnvironment.getClass()
                    .getMethod("createSession", byte[].class, optClass)
                    .invoke(ortEnvironment, modelBytes, opts);
        } finally {
            closeQuietly(opts);   // native options handle: not needed once the session exists
        }
        SESSION_POOL.offer(newSession);

        Class<?> tensorClass = Class.forName("ai.onnxruntime.OnnxTensor");
        mCreateTensor = tensorClass.getMethod("createTensor", envClass, LongBuffer.class, long[].class);
        mSessionRun   = newSession.getClass().getMethod("run", Map.class);
        mOnnxGetValue = Class.forName("ai.onnxruntime.OnnxValue").getMethod("getValue");
    }

    /**
     * Bounds the ORT intra-op pool so it does not grab every core on a large machine, WITHOUT
     * disabling spin-wait — back-to-back per-candidate embeds need the spinning thread pool to stay
     * fast (parking + re-waking a single thread per run made a heal take ~100s). A small cap
     * (≤4 threads) keeps inference parallel and quick while leaving cores for the browser. Best-effort:
     * a missing method on an older onnxruntime is ignored.
     */
    private static void capOrtThreads(Class<?> optClass, Object opts) {
        // the sessions run in parallel (one per pooled caller): share the cores among them instead of giving every session up to 4
        // spinning threads (8 sessions x 4 on a 14-core machine = 32 threads competing with the browser)
        int intra = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / Math.max(1, SESSION_POOL_SIZE)));
        try { optClass.getMethod("setIntraOpNumThreads", int.class).invoke(opts, intra); } catch (Throwable ignored) {}
        try { optClass.getMethod("setInterOpNumThreads", int.class).invoke(opts, 1); } catch (Throwable ignored) {}
    }

    private static void initTokenizer(byte[] tokenizerBytes) throws Exception {
        Path tmp = Files.createTempFile("ell-tok-", ".json");
        try {
            Files.write(tmp, tokenizerBytes);
            Class<?> cls = Class.forName("ai.djl.huggingface.tokenizers.HuggingFaceTokenizer");
            tokenizer = cls.getMethod("newInstance", Path.class).invoke(null, tmp);

            mEncode = cls.getMethod("encode", String.class);
            Class<?> encClass = Class.forName("ai.djl.huggingface.tokenizers.Encoding");
            mGetIds   = encClass.getMethod("getIds");
            mGetMask  = encClass.getMethod("getAttentionMask");
            mGetTypes = encClass.getMethod("getTypeIds");
        } finally {
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
        }
    }

    private static final String[] LABEL_FIRST_FIELDS = {
        "text", "aria-label", "placeholder", "title", "alt", "label",
        "role", "accessibility-id", "content-desc"
    };

    private static final String[] IDENTITY_FIELDS = {
        "id", "name", "resource-id", "data-testid", "data-test", "type"
    };

    /**
     * Canonical label-first document layout shared identically by the live WebElement path,
     * the batched JS-map path, {@link #buildElementDocument(ElementFingerprint)}, and
     * {@link #buildElementDocument(Map)} so training, offline validation, and online inference
     * use the exact same field order and sanitization.
     *
     * @param attr resolves an attribute name → value (or null)
     * @param tag  element tag (lowercase), or null
     * @param text element visible text (Selenium getText semantics), or null
     */
    private static String assembleDocument(java.util.function.Function<String, String> attr,
                                           String tag, String text) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        boolean hasHumanLabel = false;
        for (String field : LABEL_FIRST_FIELDS) {
            String raw = "text".equals(field) ? text : attr.apply(field);
            if (raw != null && !raw.isBlank()) {
                if (!"role".equals(field)) hasHumanLabel = true;
                String val = raw.trim();
                if ("text".equals(field) && val.length() > MAX_TEXT_CHARS) {
                    val = val.substring(0, MAX_TEXT_CHARS).trim();
                }
                appendDedupVal(parts, seen, val);
            }
        }

        appendDedupVal(parts, seen, tag);

        for (String field : IDENTITY_FIELDS) {
            String val = attr.apply(field);
            if (val == null || val.isBlank()) continue;
            if (("id".equals(field) || "name".equals(field)) && ElementFingerprint.isAutoGeneratedId(val)) {
                continue;
            }
            appendDedupVal(parts, seen, val);
        }

        for (String clsTok : ElementFingerprint.filterSemanticClassTokens(attr.apply("class"), MAX_CLASS_TOKENS)) {
            appendDedupVal(parts, seen, clsTok);
        }

        String sanitizedHref = sanitizeHref(attr.apply("href"));
        if (sanitizedHref != null && !sanitizedHref.isBlank()) {
            String[] hrefWords = sanitizedHref.trim().split("\\s+");
            if (hasHumanLabel) {
                final int maxLabeledHref = 2;
                if (hrefWords.length > maxLabeledHref) {
                    sanitizedHref = String.join(" ", java.util.Arrays.copyOfRange(
                            hrefWords, hrefWords.length - maxLabeledHref, hrefWords.length));
                }
            } else if (hrefWords.length > MAX_HREF_TOKENS) {
                sanitizedHref = hrefWords[0] + " " + hrefWords[1] + " "
                        + String.join(" ", java.util.Arrays.copyOfRange(
                                hrefWords, hrefWords.length - 3, hrefWords.length));
            }
            appendDedupVal(parts, seen, sanitizedHref);
        }

        return String.join(" ", parts).trim();
    }

    /** Precompiled once: appendDedupVal runs for every field of every candidate document (same regex as the former replaceAll). */
    private static final java.util.regex.Pattern WHITESPACE_RUN = java.util.regex.Pattern.compile("\\s+");

    private static void appendDedupVal(java.util.List<String> parts, java.util.Set<String> seen, String val) {
        if (val == null || val.isBlank()) return;
        String t = WHITESPACE_RUN.matcher(val.replace('\u00A0', ' ')).replaceAll(" ").trim();
        if (t.isEmpty()) return;
        String key = t.toLowerCase(java.util.Locale.ROOT);
        if (seen.add(key)) {
            parts.add(t);
        }
    }

    /**
     * Builds an element document by reading each attribute from the live WebElement (one WebDriver
     * round-trip per attribute). Used for single-element callers and as the fallback when the
     * batched read is unavailable.
     */
    private static String buildElementDocument(WebElement element) {
        if (element == null) return "";
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            return assembleDocument(name -> safeAttr(element, name), safeTag(element), safeText(element));
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /**
     * Builds an element document from PRE-FETCHED attributes (one batched executeScript for all
     * candidates) — eliminates ~12 per-candidate WebDriver round-trips. {@code type} and {@code text}
     * stay native because Selenium's getAttribute("type") (default "text" for inputs) and getText()
     * (rendered, whitespace-collapsed) have semantics plain JS does not replicate; reading them
     * natively keeps the document identical to {@link #buildElementDocument(WebElement)}.
     */
    private static String buildElementDocument(Map<String, Object> attrs, WebElement element) {
        String doc = buildElementDocumentV2(attrs, element);
        return (attrs != null && "v3".equals(MODEL_VERSION))
                ? Ellithium.core.ai.scoring.V3Text.join(doc, Ellithium.core.ai.scoring.V3Text.extras(attrs)) : doc;
    }

    private static String buildElementDocumentV2(Map<String, Object> attrs, WebElement element) {
        if (attrs == null) return buildElementDocument(element);
        String tag = strOf(attrs.get("tag"));
        String text = strOf(attrs.get("text"));
        String base = assembleDocument(name -> strOf(attrs.get(name)), tag, text);
        // Append custom data-* values from the batch-collected dataAttrs map
        Object da = attrs.get("dataAttrs");
        if (da instanceof java.util.Map<?, ?> dm && !dm.isEmpty()) {
            java.util.Map<String, String> custom = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<?, ?> e : dm.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    custom.put(e.getKey().toString(), e.getValue().toString());
                }
            }
            return appendCustomDataAttrs(base, custom);
        }
        return base;
    }

    private static String safeAttr(WebElement el, String name) {
        try { return el.getAttribute(name); } catch (Exception e) { return null; }
    }
    private static String safeTag(WebElement el) {
        try { return el.getTagName(); } catch (Exception e) { return null; }
    }
    private static String safeText(WebElement el) {
        try { return el.getText(); } catch (Exception e) { return null; }
    }
    private static String strOf(Object o) { return o != null ? o.toString() : null; }

    /**
     * Builds an element document from a stored {@link ElementFingerprint}, using the SAME canonical
     * field order as {@link #buildElementDocument(WebElement)} so calibration scores documents in the
     * exact shape the model sees at train and inference time (no third doc format).
     *
     * <p>Delegates to {@link #assembleDocument} with a lambda resolver from fingerprint getters —
     * this guarantees automatic field-order parity with the live/batched paths even when new fields
     * (e.g. Appium resource-id, accessibility-id) are added to ElementFingerprint. Null fields are
     * silently skipped, matching the behaviour of the live builder when an attribute is absent.
     */
    static String buildElementDocument(ElementFingerprint fp) {
        if (fp == null) return "";
        String base = assembleDocument(name -> switch (name) {
            case "id"               -> fp.getId();
            case "name"             -> fp.getName();
            case "resource-id"      -> fp.getResourceId();
            case "accessibility-id" -> fp.getAccessibilityId();
            case "content-desc"     -> fp.getContentDesc();
            case "class"            -> fp.getClassName();
            case "aria-label"       -> fp.getAriaLabel();
            case "role"             -> fp.getRole();
            case "placeholder"      -> fp.getPlaceholder();
            case "data-testid"      -> fp.getDataTestId();
            case "data-test"        -> fp.getDataTest();
            case "data-cy"          -> fp.getDataCy();
            case "data-qa"          -> fp.getDataQa();
            case "title"            -> fp.getTitle();
            case "type"             -> fp.getType();
            case "label"            -> fp.getLabel();
            case "alt"              -> fp.getAlt();
            case "href"             -> fp.getHref();
            default                 -> null;
        }, fp.getTagName(), fp.getText());
        return appendCustomDataAttrs(base, fp.getCustomDataAttrs());
    }

    /**
     * Builds an element document from a plain attribute map (offline / measurement use — the Tier-3
     * validation mini-set). Uses the SAME {@link #assembleDocument} field ordering as the live paths,
     * so a candidate scored offline is byte-identical to what the model sees at serve time. Keys are
     * the canonical field names (id, name, resource-id, accessibility-id, aria-label, content-desc,
     * role, placeholder, data-testid, data-test, title, type, label, class) plus {@code tag} and
     * {@code text}. Missing keys are skipped.
     */
    static String buildElementDocument(Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) return "";
        return assembleDocument(attrs::get, attrs.get("tag"), attrs.get("text"));
    }

    private static final java.util.Set<String> GENERIC_URL_WORDS = java.util.Set.of(
            "http", "https", "www", "com", "org", "net", "htm", "html", "php", "ref", "token", "action", "target", "page", "true", "false"
    );

    static String sanitizeHref(String href) {
        if (href == null || href.isBlank()) return null;
        String hLower = href.trim().toLowerCase(java.util.Locale.ROOT);
        if ("#".equals(hLower) || hLower.startsWith("javascript:") || hLower.startsWith("void(")) {
            return null;
        }
        String clean = ElementFingerprint.sanitizeUrlQuery(href);
        String stripped = ElementFingerprint.stripHost(clean);
        boolean isRootOnly = clean.contains("://") && (stripped.isEmpty() || "/".equals(stripped));
        String source = isRootOnly ? ElementFingerprint.extractNormalizedHost(clean) : stripped;
        String decoded;
        try {
            decoded = java.net.URLDecoder.decode(source, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            decoded = source;
        }
        String[] words = decoded.split("[^a-zA-Z0-9]+");
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String w : words) {
            String wl = w.toLowerCase(java.util.Locale.ROOT).trim();
            if (wl.length() >= 2 && wl.length() <= 25 && !GENERIC_URL_WORDS.contains(wl)
                    && !hasOpaqueHrefDigits(wl)) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(wl);
                if (++count >= 8) break;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static boolean hasOpaqueHrefDigits(String wl) {
        int consecutive = 0;
        for (int i = 0; i < wl.length(); i++) {
            char c = wl.charAt(i);
            if (c >= '0' && c <= '9') {
                if (++consecutive >= 3) return true;
            } else {
                consecutive = 0;
            }
        }
        return false;
    }

    private static boolean isBlankStr(String s) {
        return s == null || s.isBlank();
    }

    /** Appends custom data-* attribute values (e.g. data-automation-id) to the document tail. */
    private static String appendCustomDataAttrs(String base, java.util.Map<String, String> custom) {
        if (custom == null || custom.isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base);
        for (java.util.Map.Entry<String, String> entry : custom.entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null || v.isBlank()) continue;
            String kl = k.toLowerCase(java.util.Locale.ROOT);
            if (kl.startsWith("data-ellithium-")
                    || "data-testid".equals(kl) || "data-test".equals(kl)
                    || "data-cy".equals(kl) || "data-qa".equals(kl)) {
                continue;
            }
            sb.append(" ").append(v.trim().toLowerCase(java.util.Locale.ROOT));
        }
        return sb.toString().trim();
    }


    private static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = is.read(chunk)) != -1) buf.write(chunk, 0, n);
        return buf.toByteArray();
    }
}

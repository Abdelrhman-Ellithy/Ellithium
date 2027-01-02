package Ellithium.core.ai;

import Ellithium.core.ai.reporting.AIHealingReporter;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Structured per-heal-attempt telemetry for all tiers.
 *
 * <p>Records tier, broken locator, healed locator, similarity score, success flag,
 * thread name, and ISO timestamp for every heal attempt. Flushed to JSON at suite end
 * by {@link AIHealingReporter#generateReport()}.</p>
 *
 * <p>Thread-safe: uses {@link ConcurrentLinkedQueue} for lock-free enqueue and
 * volatile-read snapshot for flush.</p>
 */
public class HealingTelemetryStore {

    private static final String OUTPUT_FILE =
            Ellithium.config.management.ConfigContext.getOutputFolder() + File.separator + "healing-telemetry.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // a deque so the effect check can walk newest-first without copying the whole history
    private static final java.util.concurrent.ConcurrentLinkedDeque<TelemetryRecord> records =
            new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static final AtomicInteger recordCount = new AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean CAP_WARNED = new java.util.concurrent.atomic.AtomicBoolean(false);

    // Secondary index: testId → records for that test. Enables O(heals-in-test) markTestFailed
    // instead of O(all-records). CopyOnWriteArrayList is safe for concurrent add + iteration.
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.CopyOnWriteArrayList<TelemetryRecord>> byTestId =
            new java.util.concurrent.ConcurrentHashMap<>();

    // Secondary index: tier → records for that tier. Enables O(tier-records) getRecordsForTier()
    // instead of O(all-records) stream filter — important for calibration on large suites.
    // ConcurrentLinkedQueue: O(1) append (a copy-on-write list copied the whole tier on every record)
    private static final java.util.concurrent.ConcurrentHashMap<Integer,
            java.util.concurrent.ConcurrentLinkedQueue<TelemetryRecord>> byTier =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final ThreadLocal<String> CURRENT_TEST = new ThreadLocal<>();
    private static final String CLEARED = "";

    // Per-thread backstop marker: HealingOrchestrator clears this before invoking a tier and checks
    // it after, so a tier whose internal code path forgets to call record() on some exit still gets
    // a minimum telemetry entry — closing the "silent Tier-2 failure" class of bug structurally
    // instead of relying on every early-return in every tier remembering to record. ThreadLocal is
    // safe here because one thread only ever runs one heal() attempt at a time (never nested).
    private static final ThreadLocal<Boolean> RECORDED_THIS_ATTEMPT = ThreadLocal.withInitial(() -> false);

    /** Call before invoking a tier's heal() so a later {@link #wasRecordedSinceMark()} can detect it. */
    public static void markAttemptStart() {
        RECORDED_THIS_ATTEMPT.set(false);
    }

    /** True if {@code record(...)} was called on this thread since the last {@link #markAttemptStart()}. */
    public static boolean wasRecordedSinceMark() {
        return RECORDED_THIS_ATTEMPT.get();
    }

    /** Sets the test identifier for the current thread so subsequent heals are attributed to it. */
    public static void setCurrentTest(String testId) {
        CURRENT_TEST.set(testId == null ? CLEARED : testId);
    }

    /**
     * Checks if a test method/identifier has recorded AI heals.
     *
     * @param testId Test name or identifier
     * @return true if heals were recorded for this test
     */
    public static boolean hasHealsForTest(String testId) {
        if (testId == null) return false;
        var list = byTestId.get(testId);
        return list != null && !list.isEmpty();
    }

    /** Clears the current-thread test attribution — heals recorded after this call get null testId. */
    public static void clearCurrentTest() {
        // the CLEARED marker is deliberate, not a leak: "cleared" opts out of attribution, while an unset value falls back to
        // TestContext in record() (one interned "" per pooled thread). The per-attempt flag carries no meaning between tests: removed.
        CURRENT_TEST.set(CLEARED);
        RECORDED_THIS_ATTEMPT.remove();
    }

    /** Returns the current-thread test identifier, or null if cleared/unset. */
    public static String getCurrentTest() {
        String test = CURRENT_TEST.get();
        return (test == null || test.equals(CLEARED)) ? null : test;
    }

    /** The test that a heal on this thread belongs to: the one that was set, else the one of the running test, or null. */
    public static String attributedTest() {
        String manual = CURRENT_TEST.get();
        if (manual == null) {
            return Ellithium.core.execution.context.TestContext.testId();
        }
        return manual.isEmpty() ? null : manual;
    }

    /**
     * Records a single heal attempt (legacy 5-arg form — no query/category context).
     *
     * @param tier          1 = Algorithmic, 2 = Semantic, 3 = ONNX Embedding, 4 = LLM
     * @param brokenLocator The locator that failed (e.g., "By.id: loginBtn")
     * @param healedLocator The healed locator string, or null if healing failed
     * @param score         Similarity / confidence score (0.0–1.0), or 0.0 on failure
     * @param success       Whether the heal attempt produced a usable element (used) vs fell through
     */
    public static void record(int tier, String brokenLocator, String healedLocator,
                               double score, boolean success) {
        record(tier, brokenLocator, healedLocator, score, success, null, null, null);
    }

    /**
     * Records a single heal attempt with full Tier-3 context (B2 instrumentation).
     *
     * @param query    The semantic query string served to the model (debug + fallthrough analysis)
     * @param category Element category for this action — READABLE / CLICKABLE / INPUT (per-class rates)
     */
    public static void record(int tier, String brokenLocator, String healedLocator,
                               double score, boolean success, String query, String category) {
        record(tier, brokenLocator, healedLocator, score, success, query, category, null);
    }

    /**
     * As the 7-arg overload, additionally tagging WHICH scoring path within the tier produced this
     * record (e.g. Tier 2's {@code "shortlist-single"} / {@code "shortlist-clear"} / {@code "full-scan"}
     * / {@code "backstop"}) as a structured field, instead of encoding it as a suffix on {@code query}.
     */
    public static void record(int tier, String brokenLocator, String healedLocator,
                               double score, boolean success, String query, String category,
                               String path) {
        RECORDED_THIS_ATTEMPT.set(true);
        int max = Ellithium.core.ai.config.AIConfigLoader.getTelemetryMaxRecords();
        String testId = attributedTest();
        TelemetryRecord rec = new TelemetryRecord(tier, brokenLocator, healedLocator, score, success,
                query, category, testId, path);
        records.add(rec);
        if (rec.testId != null) {
            byTestId.computeIfAbsent(rec.testId,
                    k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(rec);
        }
        byTier.computeIfAbsent(rec.tier,
                k -> new java.util.concurrent.ConcurrentLinkedQueue<>()).add(rec);
        int n = recordCount.incrementAndGet();
        if (max > 0 && n > max) {
            boolean dropped = false;
            while (recordCount.get() > max) {
                TelemetryRecord evicted = records.poll();
                if (evicted != null) {
                    n = recordCount.decrementAndGet();
                    dropped = true;
                    if (evicted.testId != null) {
                        java.util.concurrent.CopyOnWriteArrayList<TelemetryRecord> tl =
                                byTestId.get(evicted.testId);
                        if (tl != null) tl.remove(evicted);
                    }
                    java.util.concurrent.ConcurrentLinkedQueue<TelemetryRecord> tl2 =
                            byTier.get(evicted.tier);
                    // records and the per-tier queues are both oldest-first: the evicted record is that queue's head (O(1));
                    // the O(n) remove stays only as the fallback
                    if (tl2 != null && !(tl2.peek() == evicted && tl2.poll() == evicted)) tl2.remove(evicted);
                } else break;
            }
            if (dropped && CAP_WARNED.compareAndSet(false, true)) {   // once per run (was one WARN per record past the cap)
                Reporter.log("[TELEMETRY] Record limit (" + max + ") reached — oldest entries evicted. "
                        + "Increase ai.telemetry.maxRecords to retain full history.", LogLevel.WARN);
            }
        }
    }

    /**
     * False-heal detector (R9): a heal that was USED in a test that subsequently FAILED is a prime
     * suspect for a confident-wrong heal. Flags every used heal attributed to {@code testId} and logs
     * a warning. This is the only ground-truth precision signal available in production — offline
     * metrics can't see a heal that was structurally plausible but semantically wrong.
     *
     * @return the number of used heals flagged as suspect for this test
     */
    public static int markTestFailed(String testId) {
        if (testId == null) return 0;
        int flagged = 0;
        java.util.concurrent.CopyOnWriteArrayList<TelemetryRecord> testRecords = byTestId.get(testId);
        if (testRecords == null) return 0;
        for (TelemetryRecord r : testRecords) {
            if (r.success && !r.suspectWrongHeal) {
                r.suspectWrongHeal = true;
                flagged++;
                HardNegativeStore.record(testId, r.tier, r.brokenLocator, r.healedLocator, r.score, r.category);
            }
        }
        if (flagged > 0) {
            Reporter.log(String.format(java.util.Locale.ROOT,
                    "[FALSE-HEAL?] %s failed after %d used heal(s) — see healing-telemetry.json",
                    testId, flagged), LogLevel.WARN);
        }
        return flagged;
    }

    /**
     * Formats human-readable details of suspect heals that occurred during test execution.
     */
    public static String getSuspectWrongHealDetails(String testId) {
        if (testId == null) return "";
        java.util.concurrent.CopyOnWriteArrayList<TelemetryRecord> testRecords = byTestId.get(testId);
        if (testRecords == null) return "";
        StringBuilder sb = new StringBuilder();
        for (TelemetryRecord r : testRecords) {
            if (r.suspectWrongHeal) {
                if (sb.length() > 0) sb.append("; ");
                sb.append("Tier ").append(r.tier).append(": ")
                  .append(r.brokenLocator).append(" -> ").append(r.healedLocator)
                  .append(" (score: ").append(String.format(java.util.Locale.ROOT, "%.2f", r.score)).append(")");
            }
        }
        return sb.toString();
    }

    /**
     * Returns all records for a specific tier (snapshot — safe to call from any thread).
     * Per-model score distribution for offline threshold analysis.
     */
    public static List<TelemetryRecord> getRecordsForTier(int tier) {
        java.util.concurrent.ConcurrentLinkedQueue<TelemetryRecord> tierRecs = byTier.get(tier);
        return tierRecs != null ? new ArrayList<>(tierRecs) : List.of();
    }

    /**
     * Returns all records (snapshot).
     */
    public static List<TelemetryRecord> getAllRecords() {
        return new ArrayList<>(records);
    }

    /**
     * Returns the total number of recorded attempts.
     */
    public static int size() {
        return recordCount.get();
    }

    /**
     * Writes all records to {@code healing-telemetry.json} in the output folder.
     * Called by {@link AIHealingReporter#generateReport()} at suite end.
     * Non-fatal: logs a warning on write failure.
     */
    public static void flush() {
        if (records.isEmpty()) return;

        List<TelemetryRecord> snapshot = new ArrayList<>(records);
        java.nio.file.Path target = java.nio.file.Paths.get(OUTPUT_FILE);

        try {
            Ellithium.core.ai.internal.AtomicFiles.writeString(target, GSON.toJson(new TelemetryOutput(snapshot)));
            Reporter.log("HealingTelemetryStore: flushed " + snapshot.size() + " records", LogLevel.DEBUG);
            HardNegativeStore.flush();
        } catch (IOException e) {
            Reporter.log("HealingTelemetryStore: Failed to flush telemetry (non-fatal): "
                    + e.getMessage(), LogLevel.WARN);
        }
    }

    /**
     * Emits a one-block CI-visible summary (stdout via Reporter) so a team notices silent healing
     * without opening the JSON. Per-tier used/fell-through + suspect wrong-heals (B3).
     */
    public static void logConsoleSummary() {
        if (records.isEmpty()) return;
        List<TelemetryRecord> snap = new ArrayList<>(records);
        long used = snap.stream().filter(r -> r.success).count();
        long suspect = snap.stream().filter(r -> r.suspectWrongHeal).count();
        StringBuilder sb = new StringBuilder("\n======== Ellithium AI Healing Summary ========\n");
        sb.append(String.format(java.util.Locale.ROOT, "  attempts=%d  used=%d  fell-through=%d%n",
                snap.size(), used, snap.size() - used));
        for (int tier : new int[]{1, 2, 3, 4}) {
            TierSummary t = new TierSummary(tier, snap);
            if (t.attempts == 0) continue;
            sb.append(String.format(java.util.Locale.ROOT, "  Tier %d: used=%d  fell-through=%d  fallthrough=%.2f  avgScore=%.3f%n",
                    tier, t.used, t.fellThrough, t.fallthroughRate, t.avgScore));
        }
        if (suspect > 0) {
            sb.append(String.format(java.util.Locale.ROOT, "  [!] %d SUSPECT wrong-heal(s) — a used heal's test later FAILED. "
                    + "Review healing-telemetry.json.%n", suspect));
        }
        long effectMismatch = snap.stream().filter(r -> EFFECT_MISMATCH.equals(r.effectCheck)).count();
        if (effectMismatch > 0) {
            sb.append(String.format(java.util.Locale.ROOT, "  [!] %d SUSPICIOUS heal(s) — the healed element's click behaved differently "
                    + "from the original element. Review healing-telemetry.json.%n", effectMismatch));
        }
        sb.append("==============================================");
        Reporter.log(sb.toString(), suspect > 0 || effectMismatch > 0 ? LogLevel.WARN : LogLevel.INFO_GREEN);
    }

    /**
     * Derives a coarse element category from the originating action type.
     * Returns one of "CLICKABLE", "INPUT", "READABLE", or null when unknown.
     */
    public static String categoryForAction(String actionType) {
        if (actionType == null) return null;
        String a = actionType.toLowerCase(java.util.Locale.ROOT);
        if (a.contains("click") || a.contains("tap") || a.contains("press")
                || a.contains("hover") || a.contains("submit") || a.contains("toggle")) return "CLICKABLE";
        if (a.contains("send") || a.contains("type") || a.contains("input") || a.contains("settext")
                || a.contains("set") || a.contains("clear") || a.contains("select")
                || a.contains("upload") || a.contains("fill") || a.contains("enter")) return "INPUT";
        if (a.contains("get") || a.contains("read") || a.contains("text") || a.contains("extract")
                || a.contains("verify") || a.contains("check") || a.contains("assert")) return "READABLE";
        return null;
    }

    /**
     * Attaches a post-heal effect check to the latest used heal of {@code brokenLocator}: whether a click
     * on the healed element did what a click on the original element used to do (same navigation, dialog,
     * new window). A mismatch is sticky — a later matching click does not clear it.
     *
     * @param brokenLocator the original (broken) locator, as recorded by the heal
     * @param matched       true when the effects agreed
     * @param detail        what differed, or null when matched
     */
    public static void recordEffectCheck(String brokenLocator, boolean matched, String detail) {
        if (brokenLocator == null) return;
        for (java.util.Iterator<TelemetryRecord> it = records.descendingIterator(); it.hasNext(); ) {
            TelemetryRecord r = it.next();
            if (!r.success || !brokenLocator.equals(r.brokenLocator)) continue;
            if (!EFFECT_MISMATCH.equals(r.effectCheck)) {
                r.effectCheck = matched ? EFFECT_MATCH : EFFECT_MISMATCH;
                r.effectDetail = matched ? null : detail;
                if (!matched) MISMATCHED_LOCATORS.add(brokenLocator);
            }
            return;
        }
    }

    /** True when a used heal of {@code brokenLocator} was flagged: its click behaved differently from the original element's. */
    public static boolean hasEffectMismatch(String brokenLocator) {
        // O(1): checked on every healed-locator cache write and patch export (was a scan of every record). Sticky for the run, also
        // after the flagged record is evicted past the record cap: a heal whose click misbehaved is never replayed.
        return brokenLocator != null && MISMATCHED_LOCATORS.contains(brokenLocator);
    }

    /** Broken locators whose used heal was flagged by the click-effect check in this run. */
    private static final java.util.Set<String> MISMATCHED_LOCATORS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Effect-check verdicts stored on {@link TelemetryRecord#effectCheck}. */
    private static final String EFFECT_MATCH = "match";
    private static final String EFFECT_MISMATCH = "mismatch";

    /** Clears all in-memory records (for testing/reset). */
    public static void clear() {
        records.clear();
        MISMATCHED_LOCATORS.clear();
        recordCount.set(0);
        CAP_WARNED.set(false);
        byTestId.clear();
        byTier.clear();
    }

    public static class TelemetryRecord {
        public final int tier;
        public final String brokenLocator;
        public final String healedLocator;
        public final double score;
        public final boolean success;        // true = heal USED; false = fell through to the next tier
        public final String query;           // semantic query served to the model (Tier 3), may be null
        public final String category;        // READABLE / CLICKABLE / INPUT, may be null
        public final String testId;          // owning test (for the false-heal detector), may be null
        public volatile boolean suspectWrongHeal; // set by markTestFailed when the owning test failed
        public final String threadName;
        public final String timestamp;
        public final String path;            // which scoring path within the tier produced this record
                                              // (e.g. "shortlist-single", "full-scan", "backstop"), may be null
        volatile String effectCheck;   // post-heal click effect: "match" / "mismatch"; null = not checked
        volatile String effectDetail; // what differed on a mismatch, may be null
        /** Post-heal click effect: {@code match} / {@code mismatch}; null when the click was not checked. */
        public String getEffectCheck() { return effectCheck; }
        /** What differed on a mismatch; may be null. */
        public String getEffectDetail() { return effectDetail; }

        TelemetryRecord(int tier, String brokenLocator, String healedLocator, double score,
                        boolean success, String query, String category, String testId, String path) {
            this.tier = tier;
            this.brokenLocator = brokenLocator;
            this.healedLocator = healedLocator;
            this.score = score;
            this.success = success;
            this.query = query;
            this.category = category;
            this.testId = testId;
            this.suspectWrongHeal = false;
            this.threadName = Thread.currentThread().getName();
            this.timestamp = Instant.now().toString();
            this.path = path;
        }
    }

    @SuppressWarnings("unused")
    private static class TelemetryOutput {
        final int schemaVersion = Ellithium.core.reporting.internal.RunReport.SCHEMA_VERSION;
        final String runId = Ellithium.core.reporting.internal.RunReport.runId();
        final String generatedAt = Instant.now().toString();
        final int totalRecords;
        final long successCount;
        final long failureCount;
        final long suspectWrongHeals;     // used heals whose owning test later failed (R9)
        final TierSummary tier1;
        final TierSummary tier2;
        final TierSummary tier3;
        final TierSummary tier4;
        final List<TelemetryRecord> records;

        TelemetryOutput(List<TelemetryRecord> records) {
            this.records = records;
            this.totalRecords = records.size();
            this.successCount = records.stream().filter(r -> r.success).count();
            this.failureCount = records.stream().filter(r -> !r.success).count();
            this.suspectWrongHeals = records.stream().filter(r -> r.suspectWrongHeal).count();
            this.tier1 = new TierSummary(1, records);
            this.tier2 = new TierSummary(2, records);
            this.tier3 = new TierSummary(3, records);
            this.tier4 = new TierSummary(4, records);
        }
    }

    @SuppressWarnings("unused")
    private static class TierSummary {
        final int tier;
        final long attempts;
        final long used;             // heals used (success=true)
        final long fellThrough;      // attempts that fell through to the next tier (success=false)
        final double fallthroughRate;// fellThrough / attempts — the B0.5/B4 decision signal
        final long suspectWrongHeals;// used heals whose owning test later failed
        final double avgScore;

        TierSummary(int tier, List<TelemetryRecord> records) {
            this.tier = tier;
            List<TelemetryRecord> tierRecs = records.stream()
                    .filter(r -> r.tier == tier).collect(Collectors.toList());
            this.attempts = tierRecs.size();
            this.used = tierRecs.stream().filter(r -> r.success).count();
            this.fellThrough = tierRecs.stream().filter(r -> !r.success).count();
            this.fallthroughRate = tierRecs.isEmpty() ? 0.0 : (double) fellThrough / attempts;
            this.suspectWrongHeals = tierRecs.stream().filter(r -> r.suspectWrongHeal).count();
            this.avgScore = tierRecs.isEmpty() ? 0.0
                    : tierRecs.stream().mapToDouble(r -> r.score).average().orElse(0.0);
        }
    }
}

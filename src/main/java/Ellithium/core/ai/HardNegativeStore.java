package Ellithium.core.ai;

import Ellithium.core.ai.internal.AtomicFiles;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Persists and indexes hard-negative healing candidates — candidates that scored highly
 * enough to heal, but resulted in subsequent test failures.
 *
 * <p>Hard-negative records are stored in {@code Test-Output/hard-negatives.json} and consumed
 * by the healing orchestrator to reject locators already known to be false heals for a given broken locator.</p>
 */
public final class HardNegativeStore {

    public static final String OUTPUT_FILE = Ellithium.config.management.ConfigContext.DEFAULT_OUTPUT_FOLDER
            + File.separator + "hard-negatives.json";
    public static final String DISABLE_DISK_PROPERTY = "ellithium.ai.disableHardNegativeDisk";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static boolean isDiskDisabled() {
        return Boolean.getBoolean(DISABLE_DISK_PROPERTY);
    }

    public record HardNegativeRecord(
            String testId,
            int tier,
            String brokenLocator,
            String falseHealedLocator,
            double score,
            String actionType,
            String timestamp
    ) {}

    private static final CopyOnWriteArrayList<HardNegativeRecord> records = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<String, Set<String>> knownFalseLocators = new ConcurrentHashMap<>();
    private static volatile boolean loaded = false;

    private HardNegativeStore() {}

    /**
     * Initializes the store by loading historical hard negatives from disk if present.
     */
    public static synchronized void initialize() {
        if (loaded) return;
        if (!isDiskDisabled()) {
            loadFromDisk();
        }
        loaded = true;
    }

    /**
     * Records a hard-negative healing event.
     */
    public static void record(String testId, int tier, String brokenLocator,
                              String falseHealedLocator, double score, String actionType) {
        if (brokenLocator == null || falseHealedLocator == null) return;
        initialize();

        HardNegativeRecord record = new HardNegativeRecord(
                testId,
                tier,
                brokenLocator,
                falseHealedLocator,
                score,
                actionType,
                Instant.now().toString()
        );

        // one record per (broken, false-healed) pair: the veto is the pair, and a repeat no longer grows the file each run
        if (knownFalseLocators.computeIfAbsent(brokenLocator, k -> ConcurrentHashMap.newKeySet())
                .add(falseHealedLocator)) {
            records.add(record);
        }
        Reporter.log("[HARD-NEGATIVE] Recorded suspect false heal: " + brokenLocator + " -> " + falseHealedLocator
                + " (score: " + String.format(Locale.ROOT, "%.2f", score) + ")", LogLevel.WARN);
    }

    /**
     * Checks if a candidate locator is a known hard-negative for the given broken locator.
     */
    public static boolean isHardNegative(String brokenLocator, String candidateLocator) {
        if (brokenLocator == null || candidateLocator == null) return false;
        if (!loaded) initialize();   // volatile check first: no class lock on every heal once loaded
        Set<String> bad = knownFalseLocators.get(brokenLocator);
        return bad != null && bad.contains(candidateLocator);
    }

    /**
     * Returns a snapshot of all recorded hard negatives.
     */
    public static List<HardNegativeRecord> getAllRecords() {
        initialize();
        return new ArrayList<>(records);
    }

    /**
     * Flushes recorded hard negatives to disk.
     */
    public static synchronized void flush() {
        if (isDiskDisabled() || records.isEmpty()) return;
        try {
            java.nio.file.Path path = java.nio.file.Paths.get(OUTPUT_FILE);
            // under a cross-process lock: keep the pairs another fork wrote since this one loaded, then replace the
            // file atomically (was: overwritten in place, so a crash left a truncated file and its vetoes were lost)
            int written = AtomicFiles.withFileLock(java.nio.file.Paths.get(OUTPUT_FILE + ".lock"), () -> {
                List<HardNegativeRecord> out = new ArrayList<>(records);
                java.util.Set<String> pairs = new java.util.HashSet<>();
                for (HardNegativeRecord r : out) pairs.add(pairKey(r));
                for (HardNegativeRecord r : readFile(path)) {
                    if (pairs.add(pairKey(r))) out.add(r);
                }
                AtomicFiles.writeString(path, GSON.toJson(out));
                return out.size();
            });
            Reporter.log("[HARD-NEGATIVE] Persisted " + written + " hard negative(s) to " + OUTPUT_FILE,
                    LogLevel.INFO_GREEN);
        } catch (IOException e) {
            Reporter.log("[HARD-NEGATIVE] Failed to persist hard negatives: " + e.getMessage(), LogLevel.WARN);
        }
    }

    /**
     * Loads hard negatives from disk if available.
     */
    private static void loadFromDisk() {
        try {
            for (HardNegativeRecord r : readFile(java.nio.file.Paths.get(OUTPUT_FILE))) {
                if (knownFalseLocators.computeIfAbsent(r.brokenLocator(), k -> ConcurrentHashMap.newKeySet())
                        .add(r.falseHealedLocator())) {
                    records.add(r);
                }
            }
        } catch (Exception e) {
            Reporter.log("[HARD-NEGATIVE] Could not load prior hard negatives: " + e.getMessage(), LogLevel.DEBUG);
        }
    }

    /** The valid records of the hard-negative file; empty when there is no file. */
    private static List<HardNegativeRecord> readFile(java.nio.file.Path path) throws IOException {
        List<HardNegativeRecord> out = new ArrayList<>();
        if (!java.nio.file.Files.exists(path)) return out;
        try (FileReader reader = new FileReader(path.toFile(), java.nio.charset.StandardCharsets.UTF_8)) {
            Type listType = new TypeToken<ArrayList<HardNegativeRecord>>() {}.getType();
            List<HardNegativeRecord> loadedList = GSON.fromJson(reader, listType);
            if (loadedList != null) {
                for (HardNegativeRecord r : loadedList) {
                    if (r != null && r.brokenLocator() != null && r.falseHealedLocator() != null) out.add(r);
                }
            }
        } catch (com.google.gson.JsonParseException e) {
            throw new IOException("unreadable " + path + ": " + e.getMessage(), e);
        }
        return out;
    }

    private static String pairKey(HardNegativeRecord r) {
        return r.brokenLocator().length() + ":" + r.brokenLocator() + r.falseHealedLocator();   // length-prefixed: no collisions
    }

    /**
     * Clears in-memory records (primarily for testing).
     */
    public static synchronized void clear() {
        records.clear();
        knownFalseLocators.clear();
        loaded = false;
    }
}

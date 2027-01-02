package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Embedded SQLite storage for Tier 1 baseline fingerprints.
 *
 * <p>Provides ACID guarantees, page-level atomic writes with WAL (Write-Ahead Logging),
 * and indexed lookups, avoiding full-file JSON rewriting during test executions.</p>
 */
class BaselineSqliteStorage {

    static final String DEFAULT_DB_FILE = Ellithium.config.management.ConfigContext.DEFAULT_OUTPUT_FOLDER
            + File.separator + "healing-baselines.db";
    private static final Gson GSON = new GsonBuilder().create();
    private static final Type LIST_TYPE = new TypeToken<List<ElementFingerprint>>() {}.getType();

    private final Path dbPath;
    private final String jdbcUrl;
    private volatile boolean initialized = false;
    /** Set when the database cannot be used at all (read-only, unopenable, still corrupt after quarantine): every operation is a no-op. */
    private volatile boolean unusable = false;

    private static final BaselineSqliteStorage DEFAULT_INSTANCE =
            new BaselineSqliteStorage(Paths.get(DEFAULT_DB_FILE));

    static BaselineSqliteStorage getDefault() {
        return DEFAULT_INSTANCE;
    }

    BaselineSqliteStorage(Path dbPath) {
        this.dbPath = dbPath;
        this.jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
    }

    Path getDbPath() {
        return dbPath;
    }

    /**
     * Creates the schema once. A file that is not a database (corrupt, truncated, overwritten) is moved aside to
     * {@code healing-baselines.db.corrupt-<time>} (kept for inspection) and a fresh database is created; a database that still cannot be
     * opened or written (read-only file, no permission) is marked unusable, logged once, and every later operation becomes a no-op, so
     * the baseline store falls back to its JSON mirror instead of failing or logging on every call.
     */
    synchronized void ensureInitialized() {
        if (initialized || unusable) return;
        try {
            createSchema();
            initialized = true;
        } catch (Exception e) {
            if (isCorruption(e) && quarantine()) {
                try {
                    createSchema();
                    initialized = true;
                    return;
                } catch (Exception again) {
                    e = again;
                }
            }
            unusable = true;
            Reporter.log("BaselineSqliteStorage: database unusable (" + e.getMessage() + ") — baselines use the JSON mirror for this run",
                    LogLevel.WARN);
        }
    }

    private void createSchema() throws Exception {
        if (dbPath.getParent() != null) {
            Files.createDirectories(dbPath.getParent());
        }
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS baselines ("
                    + "locator_key TEXT PRIMARY KEY, "
                    + "fingerprints_json TEXT NOT NULL, "
                    + "last_seen_epoch INTEGER NOT NULL);");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_baselines_last_seen ON baselines(last_seen_epoch);");
        }
    }

    /** SQLite's "not a database" / "malformed" errors (SQLITE_NOTADB 26, SQLITE_CORRUPT 11). */
    static boolean isCorruption(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && (sql.getErrorCode() == 26 || sql.getErrorCode() == 11)) return true;
            String m = t.getMessage() == null ? "" : t.getMessage().toLowerCase(java.util.Locale.ROOT);
            if (m.contains("not a database") || m.contains("malformed") || m.contains("sqlite_corrupt") || m.contains("sqlite_notadb")) return true;
        }
        return false;
    }

    /** Moves a corrupt database (and its WAL / shared-memory files) aside; true when the path is free afterwards. */
    private boolean quarantine() {
        String stamp = String.valueOf(System.currentTimeMillis());
        try {
            for (String suffix : new String[]{"", "-wal", "-shm"}) {
                Path f = Paths.get(dbPath + suffix);
                if (Files.exists(f)) Files.move(f, Paths.get(dbPath + suffix + ".corrupt-" + stamp));
            }
            Reporter.log("BaselineSqliteStorage: corrupt database moved to " + dbPath.getFileName() + ".corrupt-" + stamp
                    + " — a fresh one is created", LogLevel.WARN);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    boolean isUnusable() {
        return unusable;
    }

    private Connection openConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(jdbcUrl);
        try (Statement s = conn.createStatement()) {
            // the busy timeout first: switching to WAL already needs the lock another JVM may hold
            s.execute("PRAGMA busy_timeout=5000;");
            s.execute("PRAGMA journal_mode=WAL;");
            s.execute("PRAGMA synchronous=NORMAL;");
        } catch (SQLException e) {
            try { conn.close(); } catch (SQLException ignored) { }
            throw e;
        }
        return conn;
    }

    boolean isEmpty() {
        if (!Files.exists(dbPath)) return true;
        ensureInitialized();
        if (unusable) return true;
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM baselines")) {
            if (rs.next()) {
                return rs.getInt(1) == 0;
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: isEmpty check failed: " + e.getMessage(), LogLevel.DEBUG);
        }
        return true;
    }

    int count() {
        if (!Files.exists(dbPath)) return 0;
        ensureInitialized();
        if (unusable) return 0;
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM baselines")) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: count check failed: " + e.getMessage(), LogLevel.DEBUG);
        }
        return 0;
    }

    Map<String, List<ElementFingerprint>> loadAll() {
        if (!Files.exists(dbPath)) return Collections.emptyMap();
        ensureInitialized();
        if (unusable) return Collections.emptyMap();
        Map<String, List<ElementFingerprint>> result = new LinkedHashMap<>();
        String sql = "SELECT locator_key, fingerprints_json FROM baselines ORDER BY last_seen_epoch ASC";
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String key = rs.getString(1);
                String json = rs.getString(2);
                try {
                    List<ElementFingerprint> fps = GSON.fromJson(json, LIST_TYPE);
                    if (fps != null && !fps.isEmpty()) {
                        result.put(key, List.copyOf(fps));
                    }
                } catch (Exception parseErr) {
                    Reporter.log("BaselineSqliteStorage: Failed to deserialize fingerprint for " + key, LogLevel.DEBUG);
                }
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: loadAll failed: " + e.getMessage(), LogLevel.WARN);
        }
        return result;
    }

    List<ElementFingerprint> get(String locatorKey) {
        if (locatorKey == null || !Files.exists(dbPath)) return null;
        ensureInitialized();
        if (unusable) return null;
        String sql = "SELECT fingerprints_json FROM baselines WHERE locator_key = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, locatorKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String json = rs.getString(1);
                    return GSON.fromJson(json, LIST_TYPE);
                }
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: get failed for key " + locatorKey + ": " + e.getMessage(), LogLevel.DEBUG);
        }
        return null;
    }

    void upsert(String locatorKey, List<ElementFingerprint> fingerprints) {
        if (locatorKey == null || fingerprints == null || fingerprints.isEmpty()) return;
        ensureInitialized();
        if (unusable) return;
        long maxEpoch = fingerprints.stream()
                .mapToLong(ElementFingerprint::getLastSeenEpoch)
                .max().orElse(System.currentTimeMillis());
        String json = GSON.toJson(fingerprints);
        String sql = "INSERT INTO baselines (locator_key, fingerprints_json, last_seen_epoch) "
                + "VALUES (?, ?, ?) "
                + "ON CONFLICT(locator_key) DO UPDATE SET "
                + "fingerprints_json = excluded.fingerprints_json, "
                + "last_seen_epoch = excluded.last_seen_epoch;";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, locatorKey);
            ps.setString(2, json);
            ps.setLong(3, maxEpoch);
            ps.executeUpdate();
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: upsert failed for key " + locatorKey + ": " + e.getMessage(), LogLevel.WARN);
        }
    }

    /** @return false when the batch could not be written (busy, locked or full database): the caller keeps it dirty */
    boolean upsertBatch(Map<String, List<ElementFingerprint>> entries) {
        if (entries == null || entries.isEmpty()) return true;
        ensureInitialized();
        if (unusable) return false;
        String sql = "INSERT INTO baselines (locator_key, fingerprints_json, last_seen_epoch) "
                + "VALUES (?, ?, ?) "
                + "ON CONFLICT(locator_key) DO UPDATE SET "
                + "fingerprints_json = excluded.fingerprints_json, "
                + "last_seen_epoch = excluded.last_seen_epoch;";
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (Map.Entry<String, List<ElementFingerprint>> entry : entries.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null || entry.getValue().isEmpty()) continue;
                    long maxEpoch = entry.getValue().stream()
                            .mapToLong(ElementFingerprint::getLastSeenEpoch)
                            .max().orElse(System.currentTimeMillis());
                    String json = GSON.toJson(entry.getValue());
                    ps.setString(1, entry.getKey());
                    ps.setString(2, json);
                    ps.setLong(3, maxEpoch);
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
                return true;
            } catch (SQLException ex) {
                try { conn.rollback(); } catch (SQLException rollbackFailed) { ex.addSuppressed(rollbackFailed); }
                throw ex;
            } finally {
                try { conn.setAutoCommit(true); } catch (SQLException ignored) { /* the connection is closed next anyway */ }
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: upsertBatch failed: " + e.getMessage(), LogLevel.WARN);
        }
        return false;
    }

    boolean delete(String locatorKey) {
        if (locatorKey == null || !Files.exists(dbPath)) return false;
        ensureInitialized();
        if (unusable) return false;
        String sql = "DELETE FROM baselines WHERE locator_key = ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, locatorKey);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: delete failed for key " + locatorKey + ": " + e.getMessage(), LogLevel.DEBUG);
            return false;
        }
    }

    void deleteAll() {
        if (!Files.exists(dbPath)) return;
        ensureInitialized();
        if (unusable) return;
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM baselines;");
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: deleteAll failed: " + e.getMessage(), LogLevel.DEBUG);
        }
    }

    int pruneStale(long cutoffEpoch) {
        if (cutoffEpoch <= 0 || !Files.exists(dbPath)) return 0;
        ensureInitialized();
        if (unusable) return 0;
        String sql = "DELETE FROM baselines WHERE last_seen_epoch < ?";
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, cutoffEpoch);
            return ps.executeUpdate();
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: pruneStale failed: " + e.getMessage(), LogLevel.DEBUG);
            return 0;
        }
    }

    int pruneByCount(int maxLocators) {
        if (maxLocators <= 0 || !Files.exists(dbPath)) return 0;
        ensureInitialized();
        if (unusable) return 0;
        try (Connection conn = openConnection()) {
            int currentCount;
            try (Statement s = conn.createStatement();
                 ResultSet rs = s.executeQuery("SELECT count(*) FROM baselines")) {
                currentCount = rs.next() ? rs.getInt(1) : 0;
            }
            if (currentCount <= maxLocators) return 0;
            int toEvict = currentCount - maxLocators;
            String sql = "DELETE FROM baselines WHERE locator_key IN ("
                    + "SELECT locator_key FROM baselines ORDER BY last_seen_epoch ASC LIMIT ?);";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, toEvict);
                return ps.executeUpdate();
            }
        } catch (SQLException e) {
            Reporter.log("BaselineSqliteStorage: pruneByCount failed: " + e.getMessage(), LogLevel.DEBUG);
            return 0;
        }
    }
}

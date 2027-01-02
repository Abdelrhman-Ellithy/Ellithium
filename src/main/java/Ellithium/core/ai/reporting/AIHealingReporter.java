package Ellithium.core.ai.reporting;

import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.healing.AISelfHealer;
import Ellithium.core.ai.healing.BaselineStore;
import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import Ellithium.core.reporting.internal.RunReport;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.core.ai.config.AIConfigLoader;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aggregates AI healing events during a test run and generates the end-of-run heal report (Markdown + JSON).
 *
 * <p>The report is ALWAYS generated at suite end, regardless of LOCAL or CI mode.
 * In LOCAL mode it serves as an audit trail; in CI mode it's the primary output
 * since source files are not modified directly.</p>
 */
public class AIHealingReporter {

    private static final ConcurrentLinkedQueue<HealedLocatorEntry> queuedChanges = new ConcurrentLinkedQueue<>();
    /** Heals already reported by an earlier {@link #generateReport()} of this run (the JSON lists the whole run, the markdown appends). */
    private static final List<HealedLocatorEntry> reportedThisRun = java.util.Collections.synchronizedList(new ArrayList<>());
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().create();

    /**
     * Queues a healing event with full context for the report.
     */
    public static void queueChange(String filePath, String brokenLocator, HealingResult result,
                                   String pageClassName, String methodName, String actionType, int lineNumber) {
        HealedLocatorEntry entry = new HealedLocatorEntry(filePath, brokenLocator, result,
                pageClassName, methodName, actionType, lineNumber);
        entry.step = BddStepContext.redacted(BddStepContext.current());
        entry.healId = RunReport.nextHealId();
        entry.testId = RunReport.testIdOf(HealingTelemetryStore.attributedTest());
        queuedChanges.add(entry);
    }

    /**
     * Generates the end-of-run heal report: {@code Reports/healing-report.md} (appended per run) and
     * {@code Reports/healing-report.json} (this run only), both in the output folder. Each heal lists its page,
     * broken and healed locator, tier, confidence, whether the Page Object source was patched, and the
     * post-heal click effect check (match / mismatch / unknown).
     * Call this in the test suite teardown.
     */
    public static void generateReport() {
        HealingTelemetryStore.logConsoleSummary();   // CI-visible, runs even when nothing was patched
        // Source patches are applied first so the report can say which heals were written back.
        AISelfHealer.applyDeferredPatches();
        // each heal is reported once: a second call in the same run (BDD runner + TestNG listener, several suites in one JVM) appends only
        // the heals queued since the previous one
        List<HealedLocatorEntry> fresh = new ArrayList<>();
        for (HealedLocatorEntry e; (e = queuedChanges.poll()) != null; ) fresh.add(e);
        if (fresh.isEmpty()) {
            HealingTelemetryStore.flush();
            BaselineStore.flush();
            return;
        }
        List<HealedLocatorEntry> wholeRun;
        synchronized (reportedThisRun) {
            reportedThisRun.addAll(fresh);
            wholeRun = new ArrayList<>(reportedThisRun);
        }

        File reportDir = new File(Ellithium.config.management.ConfigContext.getOutputFolder(), "Reports");
        if (!reportDir.exists() && !reportDir.mkdirs()) {
            Reporter.log("Failed to create Reports directory for AI Healing Report", LogLevel.ERROR);
            // Still persist learned state even if the report dir can't be created.
            HealingTelemetryStore.flush();
            BaselineStore.flush();
            return;
        }

        List<HealingTelemetryStore.TelemetryRecord> telemetry = HealingTelemetryStore.getAllRecords();
        writeMarkdown(new File(reportDir, "healing-report.md"), buildRows(fresh, telemetry));
        writeJson(new File(reportDir, "healing-report.json"), buildRows(wholeRun, telemetry));

        // Flush structured telemetry to JSON before baseline flush
        HealingTelemetryStore.flush();

        // Flush baseline fingerprints to disk
        BaselineStore.flush();

        checkCiHealThreshold();
    }

    /** One heal as it appears in the report. Field names are the JSON keys. */
    static final class HealReportRow {
        String healId;
        String testId;               // the test that used the heal, else null
        final String page;
        final String file;
        final String method;
        final String action;
        final int line;
        final String brokenLocator;
        final String healedLocator;
        final int tier;
        final double confidence;
        final String sourcePatch;    // patched / proposed / not-patched
        final String effectCheck;    // match / mismatch / unknown
        final String effectDetail;
        String step;                 // BDD step the heal happened in (Cucumber runs), else null
        final transient String reasoning;

        private HealReportRow(String file, String brokenLocator, HealingResult result, String page, String method,
                              String action, int line, int tier, String sourcePatch, String effectCheck, String effectDetail) {
            this.page = page;
            this.file = file;
            this.method = method;
            this.action = action;
            this.line = line;
            this.brokenLocator = brokenLocator;
            this.healedLocator = result.getNewLocatorExpression();
            this.tier = tier;
            this.confidence = result.getConfidence();
            this.sourcePatch = sourcePatch;
            this.effectCheck = effectCheck;
            this.effectDetail = effectDetail;
            this.reasoning = result.getReasoning();
        }
    }

    private static final Pattern TIER_TAG = Pattern.compile("\\[TIER (\\d)]");

    private static List<HealReportRow> buildRows(List<HealedLocatorEntry> entries,
                                                 List<HealingTelemetryStore.TelemetryRecord> telemetry) {
        List<HealReportRow> rows = new ArrayList<>();
        for (HealedLocatorEntry e : entries) {
            HealReportRow r = row(e.filePath, e.brokenLocator, e.result, e.pageClassName, e.methodName, e.actionType,
                    e.lineNumber, telemetry);
            r.step = e.step;
            r.healId = e.healId;
            r.testId = e.testId;
            rows.add(r);
        }
        return rows;
    }

    /**
     * Builds one report row. Tier comes from the heal's {@code [TIER n]} tag, else from its telemetry
     * record; the effect check is {@code mismatch} if any click on the heal was flagged, {@code match}
     * if checked clicks agreed, {@code unknown} when no learned effect existed to compare against.
     */
    static HealReportRow row(String filePath, String brokenLocator, HealingResult result, String page, String method,
                             String action, int line, List<HealingTelemetryStore.TelemetryRecord> telemetry) {
        int tier = 0;
        String effect = "unknown";
        String detail = null;
        for (HealingTelemetryStore.TelemetryRecord r : telemetry) {
            if (!r.success || r.brokenLocator == null || !r.brokenLocator.equals(brokenLocator)) continue;
            tier = r.tier;
            if ("mismatch".equals(r.getEffectCheck())) {
                effect = "mismatch";
                detail = r.getEffectDetail();
            } else if ("match".equals(r.getEffectCheck()) && !"mismatch".equals(effect)) {
                effect = "match";
            }
        }
        Matcher m = TIER_TAG.matcher(result.getReasoning() != null ? result.getReasoning() : "");
        if (m.find()) tier = Integer.parseInt(m.group(1));
        return new HealReportRow(filePath, brokenLocator, result, page, method, action, line, tier,
                sourcePatchStatus(filePath, result), effect, detail);
    }

    /**
     * Whether the heal was written back to its Page Object: {@code patched} when the source now holds the
     * healed locator, {@code proposed} when CI / proposal mode exported it instead, {@code not-patched}
     * otherwise (strategy does not patch, confidence below the store threshold, unknown source, or the
     * write did not happen).
     */
    static String sourcePatchStatus(String filePath, HealingResult result) {
        if (filePath == null || "unknown".equals(filePath)) return "not-patched";
        if (AIConfigLoader.getHealingStrategy() != HealingStrategy.HEAL_AND_NOTIFY) return "not-patched";
        if (result.getConfidence() < AIConfigLoader.getHealingStoreThreshold()) return "not-patched";
        if (AIConfigLoader.isCI() || AIConfigLoader.isProposalMode()) return "proposed";
        try {
            Path source = Paths.get(filePath);
            String expr = result.getNewLocatorExpression();
            return expr != null && Files.isRegularFile(source) && Files.readString(source).contains(expr)
                    ? "patched" : "not-patched";
        } catch (Exception ex) {
            return "not-patched";
        }
    }

    static void writeMarkdown(File reportFile, List<HealReportRow> rows) {
        try (FileWriter writer = new FileWriter(reportFile, java.nio.charset.StandardCharsets.UTF_8, true)) {
            writer.write(renderMarkdown(rows));
            Reporter.log("AI Healing Report generated at: " + reportFile.getAbsolutePath(), LogLevel.INFO_GREEN);
        } catch (IOException e) {
            Reporter.log("Failed to write AI Healing Report: " + e.getMessage(), LogLevel.ERROR);
        }
    }

    /** A table cell's text: a pipe would end the cell and a line break the row, so both are escaped / folded. */
    static String mdText(String v) {
        if (v == null) return "-";
        return v.replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    /** A cell in a code span: a backtick inside is fenced with double backticks (CommonMark); pipes and line breaks as in mdText. */
    static String mdCode(String v) {
        String t = v == null ? "" : v.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
        return t.contains("`") ? "`` " + t + " ``" : "`" + t + "`";
    }

    static String renderMarkdown(List<HealReportRow> rows) {
        StringBuilder w = new StringBuilder();
        w.append("\n---\n\n## Run: ")
                .append(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
                .append(" (").append(RunReport.runId()).append(")\n\n");
        w.append("The following locators failed during execution and were healed by the AI Engine.\n\n");
        w.append("| # | Page | File | Method | Action | Broken Locator | Healed Locator | Tier | Confidence | Source | Effect |\n");
        w.append("|---|------|------|--------|--------|----------------|----------------|------|------------|--------|--------|\n");
        int index = 1;
        for (HealReportRow r : rows) {
            w.append("| ").append(index++)
                    .append(" | ").append(r.page != null ? mdText(r.page) : "-")
                    .append(" | ").append(mdCode(r.file != null ? r.file : "unknown"))
                    .append(" | ").append(r.method != null ? mdText(r.method) : "-")
                    .append(" | ").append(r.action != null ? mdText(r.action) : "-")
                    .append(" | ").append(mdCode(r.brokenLocator))
                    .append(" | ").append(mdCode(r.healedLocator))
                    .append(" | ").append(r.tier > 0 ? String.valueOf(r.tier) : "-")
                    .append(" | ").append(String.format(Locale.ROOT, "%.2f", r.confidence))
                    .append(" | ").append(mdText(r.sourcePatch))
                    .append(" | ").append("mismatch".equals(r.effectCheck) ? "**mismatch**" : mdText(r.effectCheck))
                    .append(" |\n");
        }

        w.append("\n## Detailed Reasoning\n\n");
        index = 1;
        for (HealReportRow r : rows) {
            w.append("### ").append(index++).append(". ").append(r.brokenLocator).append("\n");
            if (r.page != null) w.append("- **Class:** `").append(r.page).append("`\n");
            if (r.method != null) w.append("- **Method:** `").append(r.method).append("`\n");
            if (r.line > 0) w.append("- **Line:** ").append(r.line).append("\n");
            if (r.step != null) w.append("- **BDD step:** ").append(r.step).append("\n");
            w.append("- **Healed to:** `").append(r.healedLocator).append("`\n");
            if (r.reasoning != null && !r.reasoning.isEmpty()) {
                w.append("- **Reasoning:** ").append(r.reasoning).append("\n");
            }
            if ("mismatch".equals(r.effectCheck)) {
                w.append("- **Suspicious heal:** ").append(r.effectDetail != null ? r.effectDetail : "click effect differed").append("\n");
            }
            w.append("\n---\n\n");
        }
        return w.toString();
    }

    static void writeJson(File reportFile, List<HealReportRow> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schemaVersion", RunReport.SCHEMA_VERSION);
        out.put("runId", RunReport.runId());
        out.put("generatedAt", Instant.now().toString());
        out.put("heals", rows.size());
        out.put("suspiciousHeals", rows.stream().filter(r -> "mismatch".equals(r.effectCheck)).count());
        out.put("records", rows);
        try (FileWriter writer = new FileWriter(reportFile, java.nio.charset.StandardCharsets.UTF_8, false)) {
            GSON.toJson(out, writer);
        } catch (IOException e) {
            Reporter.log("Failed to write AI Healing JSON report: " + e.getMessage(), LogLevel.ERROR);
        }
    }

    private static void checkCiHealThreshold() {
        int threshold = Ellithium.core.ai.config.AIConfigLoader.getCiHealAlertThreshold();
        if (threshold < 0) return;
        long usedHeals = HealingTelemetryStore.getAllRecords().stream()
                .filter(r -> r.success).count();
        if (usedHeals >= threshold) {
            Reporter.log("[CI-HEAL-ALERT] " + usedHeals + " heal(s) used this run — threshold="
                    + threshold + ". Review healing-telemetry.json and update locators.", LogLevel.ERROR);
            try {
                java.nio.file.Path statusPath = java.nio.file.Paths.get(Ellithium.config.management.ConfigContext.getOutputFolder(), ".healstatus");
                java.nio.file.Files.createDirectories(statusPath.getParent());
                java.nio.file.Files.writeString(statusPath,
                        "used=" + usedHeals + "\nthreshold=" + threshold + "\nalert=true\n");
            } catch (Exception ignored) {}
        }
    }

    private static class HealedLocatorEntry {
        final String filePath;
        final String brokenLocator;
        final HealingResult result;
        final String pageClassName;
        final String methodName;
        final String actionType;
        final int lineNumber;
        String step;
        String healId;
        String testId;

        HealedLocatorEntry(String filePath, String brokenLocator, HealingResult result,
                          String pageClassName, String methodName, String actionType, int lineNumber) {
            this.filePath = filePath;
            this.brokenLocator = brokenLocator;
            this.result = result;
            this.pageClassName = pageClassName;
            this.methodName = methodName;
            this.actionType = actionType;
            this.lineNumber = lineNumber;
        }
    }
}

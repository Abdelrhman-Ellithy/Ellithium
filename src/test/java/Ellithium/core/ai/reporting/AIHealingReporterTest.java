package Ellithium.core.ai.reporting;

import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.reporting.internal.RunReport;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class AIHealingReporterTest {

    @Test
    public void queueChange_doesNotThrow() {
        HealingResult result = new HealingResult("By.id(\"new-btn\")", 0.91, "Exact id match");
        AIHealingReporter.queueChange(
                "src/test/java/pages/LoginPage.java",
                "By.id(\"old-btn\")",
                result,
                "LoginPage",
                "clickLogin",
                "click",
                42);
        // No assertion needed — absence of exception is the contract
    }

    @Test
    public void queueChange_withNullFilePath_doesNotThrow() {
        HealingResult result = new HealingResult("By.cssSelector(\".btn\")", 0.8, "class match");
        // Should not throw even with null file path
        AIHealingReporter.queueChange(null, "By.id(\"x\")", result, null, null, null, 0);
    }

    @Test
    public void generateReport_withNoQueuedChanges_doesNotThrow() {
        // Empty queue — generateReport should flush telemetry + baseline and return without creating a report file
        AIHealingReporter.generateReport();
    }

    @Test
    public void reportRowsCarryTierPatchStatusAndEffectVerdict() throws IOException {
        Ellithium.core.ai.HealingTelemetryStore.record(2, "By.id: rpt-broken", "By.id: rpt-healed", 0.87, true);
        Ellithium.core.ai.HealingTelemetryStore.recordEffectCheck("By.id: rpt-broken", false, "expected navigation to /cart but navigated to /help");
        Ellithium.core.ai.HealingTelemetryStore.recordEffectCheck("By.id: rpt-broken", true, null);   // a mismatch is sticky
        java.util.List<Ellithium.core.ai.HealingTelemetryStore.TelemetryRecord> telemetry =
                Ellithium.core.ai.HealingTelemetryStore.getAllRecords();
        java.util.List<AIHealingReporter.HealReportRow> rows = java.util.List.of(
                AIHealingReporter.row("unknown", "By.id: rpt-broken",
                        new HealingResult("By.id(\"rpt-healed\")", 0.87, "[TIER 2]"), "CartPage", "openCart", "clickOnElement", 12, telemetry),
                AIHealingReporter.row(null, "By.id: rpt-unchecked",
                        new HealingResult("By.id(\"x\")", 0.70, "llm reasoning"), null, null, null, 0, telemetry));

        AIHealingReporter.HealReportRow first = rows.get(0), second = rows.get(1);
        Assert.assertEquals(first.tier, 2);
        Assert.assertEquals(first.effectCheck, "mismatch");
        Assert.assertTrue(first.effectDetail.contains("/help"));
        Assert.assertEquals(first.sourcePatch, "not-patched", "no source location -> nothing written back");
        Assert.assertEquals(second.effectCheck, "unknown");
        Assert.assertEquals(second.tier, 0);

        String md = AIHealingReporter.renderMarkdown(rows);
        Assert.assertTrue(md.contains("| Tier | Confidence | Source | Effect |"), md);
        Assert.assertTrue(md.contains("| CartPage |") && md.contains("| 2 | 0.87 | not-patched | **mismatch** |"), md);
        Assert.assertTrue(md.contains("- **Suspicious heal:** expected navigation to /cart"), md);

        Path json = Files.createTempFile("healing-report", ".json");
        try {
            AIHealingReporter.writeJson(json.toFile(), rows);
            com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(Files.readString(json)).getAsJsonObject();
            Assert.assertEquals(root.get("heals").getAsInt(), 2);
            Assert.assertEquals(root.get("suspiciousHeals").getAsInt(), 1);
            com.google.gson.JsonObject r0 = root.getAsJsonArray("records").get(0).getAsJsonObject();
            Assert.assertEquals(r0.get("page").getAsString(), "CartPage");
            Assert.assertEquals(r0.get("brokenLocator").getAsString(), "By.id: rpt-broken");
            Assert.assertEquals(r0.get("healedLocator").getAsString(), "By.id(\"rpt-healed\")");
            Assert.assertEquals(r0.get("effectCheck").getAsString(), "mismatch");
            Assert.assertEquals(r0.get("sourcePatch").getAsString(), "not-patched");
            Assert.assertFalse(r0.has("reasoning"));
        } finally {
            Files.deleteIfExists(json);
        }
    }

    @Test
    public void sourcePatchStatusReadsTheWrittenBackSource() throws Exception {
        java.lang.reflect.Field f = Ellithium.core.ai.config.AIConfigLoader.class.getDeclaredField("healingStrategy");
        f.setAccessible(true);
        Object saved = f.get(null);
        Path src = Files.createTempFile("LoginPage", ".java");
        try {
            f.set(null, Ellithium.Utilities.ai.HealingStrategy.HEAL_AND_NOTIFY);
            Files.writeString(src, "By login = By.id(\"login-new\");");
            HealingResult patched = new HealingResult("By.id(\"login-new\")", 0.99, "[TIER 1]");
            HealingResult notWritten = new HealingResult("By.id(\"other-new\")", 0.99, "[TIER 1]");
            boolean proposalMode = Ellithium.core.ai.config.AIConfigLoader.isCI() || Ellithium.core.ai.config.AIConfigLoader.isProposalMode();
            Assert.assertEquals(AIHealingReporter.sourcePatchStatus(src.toString(), patched), proposalMode ? "proposed" : "patched");
            Assert.assertEquals(AIHealingReporter.sourcePatchStatus(src.toString(), notWritten), proposalMode ? "proposed" : "not-patched");
            f.set(null, Ellithium.Utilities.ai.HealingStrategy.HEAL_AND_CONTINUE);
            Assert.assertEquals(AIHealingReporter.sourcePatchStatus(src.toString(), patched), "not-patched", "this strategy never patches");
        } finally {
            f.set(null, saved);
            Files.deleteIfExists(src);
        }
    }

    @Test
    public void eachHealIsReportedOnceAcrossRepeatedReports() throws IOException {
        // a BDD run calls generateReport from the Cucumber runner AND the TestNG listener; several suites can share one JVM
        String broken = "By.id: drain-once-" + System.nanoTime();
        AIHealingReporter.queueChange("unknown", broken, new HealingResult("By.id(\"drained\")", 0.9, "[TIER 1]"),
                "DrainPage", "open", "clickOnElement", 7);
        AIHealingReporter.generateReport();
        Path md = Path.of("Test-Output", "Reports", "healing-report.md");
        Path json = Path.of("Test-Output", "Reports", "healing-report.json");
        int inMarkdown = occurrences(Files.readString(md), broken);
        int inJson = occurrences(Files.readString(json), broken);
        Assert.assertTrue(inMarkdown > 0 && inJson > 0, "the heal is reported");
        AIHealingReporter.generateReport();
        Assert.assertEquals(occurrences(Files.readString(md), broken), inMarkdown, "a second report must not append the same heal again");
        Assert.assertEquals(occurrences(Files.readString(json), broken), inJson, "the JSON still lists the whole run, each heal once");
    }

    @Test
    public void twoTestsThatShareALocatorHaveTheirOwnHeals() throws IOException {
        String broken = "By.id: shared-" + System.nanoTime();
        String before = Ellithium.core.ai.HealingTelemetryStore.getCurrentTest();
        try {
            for (String test : new String[]{"shop.LoginTest.login", "shop.CartTest.pay"}) {
                Ellithium.core.ai.HealingTelemetryStore.setCurrentTest(test);
                AIHealingReporter.queueChange("unknown", broken, new HealingResult("By.id(\"new\")", 0.9, "[TIER 1]"),
                        "SharedPage", "open", "clickOnElement", 7);
            }
            AIHealingReporter.generateReport();
        } finally {
            Ellithium.core.ai.HealingTelemetryStore.setCurrentTest(before);
        }
        com.google.gson.JsonObject report = com.google.gson.JsonParser.parseString(
                Files.readString(Path.of("Test-Output", "Reports", "healing-report.json"))).getAsJsonObject();
        Assert.assertEquals(report.get("schemaVersion").getAsInt(), 1);
        Assert.assertEquals(report.get("runId").getAsString(), RunReport.runId());
        java.util.Map<String, String> heals = new java.util.TreeMap<>();
        for (com.google.gson.JsonElement heal : report.getAsJsonArray("records")) {
            com.google.gson.JsonObject fields = heal.getAsJsonObject();
            if (fields.get("brokenLocator").getAsString().equals(broken)) {
                heals.put(fields.get("testId").getAsString(), fields.get("healId").getAsString());
            }
        }
        Assert.assertEquals(heals.keySet().toString(), "[shop.CartTest.pay, shop.LoginTest.login]");
        Assert.assertEquals(new java.util.HashSet<>(heals.values()).size(), 2, heals.toString());
    }

    private static int occurrences(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }
}

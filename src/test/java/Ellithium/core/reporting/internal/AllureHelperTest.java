package Ellithium.core.reporting.internal;

import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

public class AllureHelperTest {

    @AfterMethod
    public void tearDown() {
        System.clearProperty("allure.report.name");
        System.clearProperty("report.name");
        System.clearProperty("ellithium.suite.name");
    }

    @Test
    public void testSanitizeFileName_nullAndBlank() {
        Assert.assertEquals(AllureHelper.sanitizeFileName(null), "Report");
        Assert.assertEquals(AllureHelper.sanitizeFileName(""), "Report");
        Assert.assertEquals(AllureHelper.sanitizeFileName("   "), "Report");
    }

    @Test
    public void testSanitizeFileName_replacesForbiddenCharacters() {
        String input = "test/report:name*with?bad\"chars<and>pipes|";
        String sanitized = AllureHelper.sanitizeFileName(input);
        Assert.assertFalse(sanitized.contains("/"));
        Assert.assertFalse(sanitized.contains(":"));
        Assert.assertFalse(sanitized.contains("*"));
        Assert.assertFalse(sanitized.contains("?"));
        Assert.assertFalse(sanitized.contains("\""));
        Assert.assertFalse(sanitized.contains("<"));
        Assert.assertFalse(sanitized.contains(">"));
        Assert.assertFalse(sanitized.contains("|"));
    }

    @Test
    public void testSanitizeFileName_trimsTrailingDotsAndSpaces() {
        String input = "my_report...   ";
        String sanitized = AllureHelper.sanitizeFileName(input);
        Assert.assertEquals(sanitized, "my_report");
    }

    @Test
    public void testResolveReportName_fromSystemProperty() {
        System.setProperty("allure.report.name", "SmokeSuite-{date}");
        String name = AllureHelper.resolveReportName("non_existent.properties");
        Assert.assertTrue(name.startsWith("SmokeSuite-"));
        Assert.assertFalse(name.contains("{date}"));
    }

    @Test
    public void testResolveReportName_stripsEllithiumPrefix() {
        System.setProperty("allure.report.name", "ellithium-RegressionTest");
        String name = AllureHelper.resolveReportName("non_existent.properties");
        Assert.assertEquals(name, "RegressionTest");
    }

    @Test
    public void testResolveReportName_interpolatesSuite() {
        System.setProperty("ellithium.suite.name", "CheckoutSuite");
        System.setProperty("allure.report.name", "{suite}-Run");
        String name = AllureHelper.resolveReportName("non_existent.properties");
        Assert.assertEquals(name, "CheckoutSuite-Run");
    }

    @Test
    public void testDeleteAllureResultsDir_doesNotThrow() {
        AllureHelper.deleteAllureResultsDir();
    }

    @Test
    public void testAddEnvironmentDetailsToReport_doesNotThrow() {
        AllureHelper.addEnvironmentDetailsToReport();
    }

    @Test
    public void deleteRehearsalResults_keepsFilesOfOtherProcesses() throws Exception {
        java.nio.file.Path results = java.nio.file.Files.createTempDirectory("allure-results");
        String me = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        String template = "{\"labels\":[{\"name\":\"thread\",\"value\":\"%s.main(1)\"}]}";
        java.nio.file.Files.writeString(results.resolve("aaa-result.json"), template.formatted(me));
        java.nio.file.Files.writeString(results.resolve("a-container.json"), "{\"children\":[\"aaa\"]}");
        java.nio.file.Files.writeString(results.resolve("bbb-result.json"), template.formatted("1@other"));
        java.nio.file.Files.writeString(results.resolve("b-container.json"), "{\"children\":[\"bbb\"]}");
        java.nio.file.Path old = java.nio.file.Files.writeString(results.resolve("ccc-result.json"), template.formatted(me));
        java.nio.file.Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(1_000_000));
        String before = System.getProperty("allure.results.directory");
        System.setProperty("allure.results.directory", results.toString());
        try {
            AllureHelper.deleteRehearsalResults();
        } finally {
            if (before == null) System.clearProperty("allure.results.directory");
            else System.setProperty("allure.results.directory", before);
        }
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(results)) {
            Assert.assertEquals(files.map(file -> file.getFileName().toString()).sorted().toList(),
                    java.util.List.of("b-container.json", "bbb-result.json", "ccc-result.json"));
        }
    }

    @Test
    public void deleteAllureResultsDir_keepsTheUsualFolderWhenThisRunWritesElsewhere() throws Exception {
        java.nio.file.Path usual = java.nio.file.Path.of("Test-Output", "Reports", "Allure", "allure-results");
        java.nio.file.Files.createDirectories(usual);
        java.nio.file.Path ofAnotherRun = java.nio.file.Files.writeString(usual.resolve("of-another-run.txt"), "keep");
        String before = System.getProperty("allure.results.directory");
        System.setProperty("allure.results.directory", "target/results-of-this-run");
        try {
            AllureHelper.deleteAllureResultsDir();
            Assert.assertTrue(java.nio.file.Files.exists(ofAnotherRun));
        } finally {
            if (before == null) System.clearProperty("allure.results.directory");
            else System.setProperty("allure.results.directory", before);
            java.nio.file.Files.deleteIfExists(ofAnotherRun);
        }
    }
}

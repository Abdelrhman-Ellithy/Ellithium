package Ellithium.config.Internal;

import org.testng.Assert;
import org.testng.annotations.Test;

public class VersionCheckerTest {

    @Test
    public void testSolveVersion_doesNotThrowException() {
        // Must handle both cached date and offline/connection issues gracefully
        VersionChecker.solveVersion();
    }

    @Test
    public void aMissingOrBrokenDateFileCountsAsNoCheckYet() throws java.io.IOException {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("checker", ".json");
        try {
            Assert.assertNull(VersionChecker.lastRunDate(file + ".missing"));
            java.nio.file.Files.writeString(file, "{\"LastRunDate\": ");
            Assert.assertNull(VersionChecker.lastRunDate(file.toString()));
            java.nio.file.Files.writeString(file, "{\"LastRunDate\": \"01-01-2030\"}");
            Assert.assertEquals(VersionChecker.lastRunDate(file.toString()), "01-01-2030");
        } finally {
            java.nio.file.Files.delete(file);
        }
    }

    @Test
    public void testReleaseVersion_isTheTagAndNotTheTitle() {
        // The numbers of a title are not a version: "3.0.0 ... JDK 25" was read as 3.0.025
        String titled = "{\"tag_name\":\"3.0.0\",\"name\":\"Ellithium 3.0.0 AI Self-Healing, Codegen & JDK 25 Baseline\"}";
        Assert.assertEquals(VersionChecker.releaseVersion(titled), "3.0.0");
        Assert.assertFalse(VersionChecker.isOlderVersion("3.0.0", VersionChecker.releaseVersion(titled)));
        Assert.assertTrue(VersionChecker.isOlderVersion("2.4.0", VersionChecker.releaseVersion(titled)));

        // A title without a number made every version look old
        String untitled = "{\"tag_name\":\"2.4.0\",\"name\":\"Release\"}";
        Assert.assertFalse(VersionChecker.isOlderVersion("2.4.0", VersionChecker.releaseVersion(untitled)));

        // GitHub answers an unknown or rate-limited request with a message and no tag
        Assert.assertNull(VersionChecker.releaseVersion("{\"message\":\"API rate limit exceeded\"}"));
    }

    @Test
    public void testIsOlderVersion_semanticComparisons() {
        // Obvious older versions
        Assert.assertTrue(VersionChecker.isOlderVersion("3.2.0", "3.4.0"));
        Assert.assertTrue(VersionChecker.isOlderVersion("3.3.0", "3.3.1"));   // (a version-bump search/replace had inverted this pair)
        Assert.assertFalse(VersionChecker.isOlderVersion("3.4.0", "3.3.1"));
        Assert.assertTrue(VersionChecker.isOlderVersion("2.9.9", "3.0.0"));

        // Critical bug fix: substring overlap where "3.3.10" contains "3.3.1"
        Assert.assertTrue(VersionChecker.isOlderVersion("3.3.1", "3.3.10"));
        Assert.assertFalse(VersionChecker.isOlderVersion("3.3.10", "3.3.1"));

        // Identical versions
        Assert.assertFalse(VersionChecker.isOlderVersion("3.4.0", "3.4.0"));
        Assert.assertFalse(VersionChecker.isOlderVersion("v3.4.0", "3.4.0"));

        // Newer version in use (e.g. dev snapshot or next major release)
        Assert.assertFalse(VersionChecker.isOlderVersion("4.0.0", "3.4.0"));
        Assert.assertFalse(VersionChecker.isOlderVersion("3.3.5", "3.3.4"));

        // Prefix handling
        Assert.assertTrue(VersionChecker.isOlderVersion("v3.2.0", "v3.4.0"));
        Assert.assertTrue(VersionChecker.isOlderVersion("3.2.0", "v3.4.0"));

        // Null and non-numeric safety
        Assert.assertFalse(VersionChecker.isOlderVersion(null, "3.4.0"));
        Assert.assertFalse(VersionChecker.isOlderVersion("3.4.0", null));
        Assert.assertFalse(VersionChecker.isOlderVersion(null, null));
    }
}

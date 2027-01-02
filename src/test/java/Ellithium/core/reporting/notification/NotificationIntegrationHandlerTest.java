package Ellithium.core.reporting.notification;

import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.IResultMap;
import org.testng.ITestClass;
import org.testng.ITestContext;
import org.testng.ITestNGMethod;
import org.testng.ITestResult;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Collections;
import java.util.List;
import java.util.Set;

public class NotificationIntegrationHandlerTest {

    private NotificationIntegrationHandler handler;

    @BeforeMethod
    public void setUp() {
        handler = new NotificationIntegrationHandler();
    }

    // ── helper inner classes ───────────────────────────────────────────────

    static class PlainTest {
        public void someMethod() {}
    }

    static class EllithiumAIFeaturesTest {
        public void someMethod() {}
    }

    // ── isCucumberTestByClass — superclass walk ───────────────────────────

    @Test
    public void isCucumberTest_plainClass_returnsFalse() {
        ITestResult result = mockResult("someNonCucumberTest", PlainTest.class);
        Assert.assertFalse(handler.isCucumberTest(result));
    }

    @Test
    public void isCucumberTest_classWithFeatureInName_returnsFalse() {
        ITestResult result = mockResult("someNonCucumberTest", EllithiumAIFeaturesTest.class);
        Assert.assertFalse(handler.isCucumberTest(result),
                "Class name containing 'feature' must not be misclassified as Cucumber");
    }

    // ── isCucumberTestByName ──────────────────────────────────────────────

    @Test
    public void isCucumberTest_runScenarioExactName_returnsTrue() {
        ITestResult result = mockResult("runScenario", PlainTest.class);
        Assert.assertTrue(handler.isCucumberTest(result));
    }

    @Test
    public void isCucumberTest_runScenarioPrefixed_doesNotMatch() {
        ITestResult result = mockResult("runScenario_extended", PlainTest.class);
        Assert.assertFalse(handler.isCucumberTest(result));
    }

    // ── null guards ────────────────────────────────────────────────────────

    @Test
    public void isCucumberTest_nullTestResult_doesNotThrow() {
        Assert.assertFalse(handler.isCucumberTest(null));
        Assert.assertFalse(handler.shouldExcludeFromTestNGCounting(null));
    }

    @Test
    public void isCucumberTest_nullTestClass_doesNotThrow() {
        ITestResult result = Mockito.mock(ITestResult.class);
        Mockito.when(result.getName()).thenReturn("someTest");
        Mockito.when(result.getTestClass()).thenReturn(null);

        ITestNGMethod method = Mockito.mock(ITestNGMethod.class);
        Mockito.when(result.getMethod()).thenReturn(method);
        Mockito.when(method.getConstructorOrMethod()).thenReturn(null);

        Assert.assertFalse(handler.isCucumberTest(result));
    }

    @Test
    public void collectTestResults_nullContext_doesNotThrow() {
        handler.collectTestResults(null);
    }

    @Test
    public void collectCucumberTestResult_nullParameters_doesNotThrow() {
        handler.collectCucumberTestResult(null, null, 100);
        handler.collectCucumberTestResult("   ", "passed", 200);
    }

    @Test
    public void testGenerateEmailSubject_passedAndFailedOutcomes() {
        // Outcome 1: All passed
        TestResultSummary passedSummary = new TestResultSummary(
                10, 10, 0, 0, 5000,
                Set.of(), List.of(), "Smoke Suite"
        );
        String subjectPassed = handler.generateEmailSubject(passedSummary);
        Assert.assertTrue(subjectPassed.contains("PASSED"));
        Assert.assertTrue(subjectPassed.contains("10 passed, 0 failed"));
        Assert.assertTrue(subjectPassed.contains("[Smoke Suite]"));

        // Outcome 2: With failures and skips
        TestResultSummary failedSummary = new TestResultSummary(
                10, 7, 2, 1, 8000,
                Set.of(), List.of(), "Regression Suite"
        );
        String subjectFailed = handler.generateEmailSubject(failedSummary);
        Assert.assertTrue(subjectFailed.contains("FAILED"));
        Assert.assertTrue(subjectFailed.contains("2 failed, 7 passed, 1 skipped of 10"));
        Assert.assertTrue(subjectFailed.contains("[Regression Suite]"));
    }

    // ── Retried attempts ──────────────────────────────────────────────────

    /** Counts whatever the settings of this project say about notifications. It never sends one. */
    private static NotificationIntegrationHandler counting() {
        return new NotificationIntegrationHandler() {
            @Override
            public boolean isNotificationSystemEnabled() {
                return true;
            }
        };
    }

    private static void assertCounts(TestResultSummary summary, long total, long passed, long failed, long skipped) {
        Assert.assertEquals(List.of(summary.getTotalTests(), summary.getPassedTests(), summary.getFailedTests(),
                summary.getSkippedTests()), List.of(total, passed, failed, skipped));
    }

    private static IResultMap results(ITestResult... results) {
        IResultMap map = Mockito.mock(IResultMap.class);
        Mockito.when(map.getAllResults()).thenReturn(Set.of(results));
        return map;
    }

    @Test
    public void retriedAttempt_isNotASkippedTest() {
        ITestResult attempt = mockResult("flaky", PlainTest.class);
        Mockito.when(attempt.wasRetried()).thenReturn(true);
        ITestContext context = Mockito.mock(ITestContext.class);
        Mockito.when(context.getName()).thenReturn("context");
        IResultMap passed = results(mockResult("flaky", PlainTest.class), mockResult("stable", PlainTest.class));
        IResultMap skipped = results(attempt, mockResult("dependent", PlainTest.class));
        Mockito.when(context.getPassedTests()).thenReturn(passed);
        Mockito.when(context.getSkippedTests()).thenReturn(skipped);

        NotificationIntegrationHandler counting = counting();
        counting.collectTestResults(context);
        TestResultSummary summary = counting.summarize();
        assertCounts(summary, 3, 2, 0, 1);
        String body = summary.generateHtmlEmailBody();
        Assert.assertTrue(body.contains("flaky [RETRIED]") && body.contains("dependent [SKIPPED]"), body);
    }

    @Test
    public void retriedScenario_countsOnlyItsLastAttempt() {
        NotificationIntegrationHandler counting = counting();
        ITestResult scenario = mockResult("runScenario", PlainTest.class);
        counting.collectCucumberTestResult("Log in", "FAILED", 10);
        counting.attemptIsRetried(scenario);
        counting.attemptIsRetried(scenario); // nothing is taken back twice
        counting.collectCucumberTestResult("Log in", "PASSED", 10);
        assertCounts(counting.summarize(), 1, 1, 0, 0);
    }

    @Test
    public void retriedPlainTest_doesNotChangeTheScenarioBeforeIt() {
        NotificationIntegrationHandler counting = counting();
        counting.collectCucumberTestResult("Log in", "FAILED", 10);
        counting.attemptIsRetried(mockResult("plain", PlainTest.class));
        assertCounts(counting.summarize(), 1, 0, 1, 0);
    }

    @Test
    public void testGetFailureRate_defaultZero() {
        Assert.assertEquals(handler.getFailureRate(), 0.0);
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private ITestResult mockResult(String testName, Class<?> clazz) {
        ITestResult result = Mockito.mock(ITestResult.class);
        Mockito.when(result.getName()).thenReturn(testName);

        ITestClass testClass = Mockito.mock(ITestClass.class);
        Mockito.doReturn(clazz).when(testClass).getRealClass();
        Mockito.when(result.getTestClass()).thenReturn(testClass);

        ITestNGMethod method = Mockito.mock(ITestNGMethod.class);
        Mockito.when(result.getMethod()).thenReturn(method);
        Mockito.when(method.getConstructorOrMethod()).thenReturn(null);

        return result;
    }
}

package Ellithium.core.reporting.notification;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.testng.ITestContext;
import org.testng.ITestResult;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Handles integration between the notification system and test frameworks.
 * Manages test result collection and notification sending at execution
 * completion.
 * Implements graceful error handling to prevent test execution blocking.
 */
class NotificationIntegrationHandler implements TestResultCollector {

    private NotificationConfig config;
    private NotificationSender sender;

    private final AtomicLong totalTestsExecuted = new AtomicLong(0);
    private final AtomicLong passedTestsExecuted = new AtomicLong(0);
    private final AtomicLong failedTestsExecuted = new AtomicLong(0);
    private final AtomicLong skippedTestsExecuted = new AtomicLong(0);
    private final Set<ITestResult> allFailedResults = ConcurrentHashMap.newKeySet();
    private final List<String> executedTests = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    private volatile long executionStartTime = 0;

    /** The scenario that this thread ran last, and how it was counted. TestNG decides only afterwards to run it again. */
    private final ThreadLocal<CountedScenario> lastScenario = new ThreadLocal<>();

    private record CountedScenario(AtomicLong counter, String entry, String name) {
    }

    /**
     * Default constructor that uses lazy initialization.
     * No heavy operations are performed until notifications are actually needed.
     */
    NotificationIntegrationHandler() {
        this.config = null;
        this.sender = null;
    }

    /**
     * Checks if notifications are enabled without loading the full configuration.
     * This provides early exit for performance optimization.
     * 
     * @return true if notifications are enabled, false otherwise
     */
    public boolean isNotificationSystemEnabled() {
        try {
            return NotificationConfig.isNotificationEnabledQuick();
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Lazy initialization of notification system.
     * Only initializes when notifications are actually enabled.
     */
    private void ensureNotificationSystemInitialized() {
        if ((config == null || sender == null) && isNotificationSystemEnabled()) {
            this.config = NotificationConfig.getInstance();
            this.sender = new NotificationSender();
            initializeTestResultCollection();
        }
    }

    @Override
    public void initializeTestResultCollection() {
        try {
            executionStartTime = System.currentTimeMillis();
            totalTestsExecuted.set(0);
            passedTestsExecuted.set(0);
            failedTestsExecuted.set(0);
            skippedTestsExecuted.set(0);
            allFailedResults.clear();
            executedTests.clear();
            Reporter.log("Test result collection system initialized", LogLevel.DEBUG);
        } catch (Exception e) {
            Reporter.log("Failed to initialize test result collection: " + e.getMessage(), LogLevel.ERROR);
        }
    }

    @Override
    public void collectTestResults(ITestContext context) {
        if (context == null || !isNotificationSystemEnabled()) {
            return;
        }
        try {
            ensureNotificationSystemInitialized();

            int testngTests = 0;
            int testngPassed = 0;
            int testngFailed = 0;
            int testngSkipped = 0;

            String suiteName = (context.getSuite() != null && context.getSuite().getName() != null)
                    ? context.getSuite().getName()
                    : context.getName();

            if (context.getPassedTests() != null) {
                for (ITestResult result : context.getPassedTests().getAllResults()) {
                    if (!shouldExcludeFromTestNGCounting(result)) {
                        testngPassed++;
                        testngTests++;
                        executedTests.add(formatTestResult(result, suiteName, "PASSED"));
                    }
                }
            }
            if (context.getFailedTests() != null) {
                for (ITestResult result : context.getFailedTests().getAllResults()) {
                    if (!shouldExcludeFromTestNGCounting(result)) {
                        testngFailed++;
                        testngTests++;
                        executedTests.add(formatTestResult(result, suiteName, "FAILED"));
                        allFailedResults.add(result);
                    }
                }
            }
            if (context.getSkippedTests() != null) {
                for (ITestResult result : context.getSkippedTests().getAllResults()) {
                    if (shouldExcludeFromTestNGCounting(result)) {
                        continue;
                    }
                    if (result.wasRetried()) {
                        // TestNG calls an attempt that it repeats skipped. The last attempt is the result of the test.
                        executedTests.add(formatTestResult(result, suiteName, "RETRIED"));
                    } else {
                        testngSkipped++;
                        testngTests++;
                        executedTests.add(formatTestResult(result, suiteName, "SKIPPED"));
                    }
                }
            }

            totalTestsExecuted.addAndGet(testngTests);
            passedTestsExecuted.addAndGet(testngPassed);
            failedTestsExecuted.addAndGet(testngFailed);
            skippedTestsExecuted.addAndGet(testngSkipped);

            Reporter.log("Collected TestNG test results from context: " + context.getName() +
                    " (TestNG Tests: " + testngTests + ", Passed: " + testngPassed +
                    ", Failed: " + testngFailed + ", Skipped: " + testngSkipped + ")", LogLevel.DEBUG);
        } catch (Exception e) {
            Reporter.log("Failed to collect test results from context: " + context.getName() + " - " + e.getMessage(),
                    LogLevel.ERROR);
        }
    }

    @Override
    public void collectCucumberTestResult(String scenarioName, String status, long executionTime) {
        if (!isNotificationSystemEnabled()) {
            return;
        }
        try {
            ensureNotificationSystemInitialized();
            String safeScenario = (scenarioName != null && !scenarioName.isBlank()) ? scenarioName : "Unknown Scenario";
            String safeStatus = (status != null && !status.isBlank()) ? status : "UNKNOWN";

            totalTestsExecuted.incrementAndGet();
            String entry = scenarioEntry(safeScenario, safeStatus.toUpperCase());
            executedTests.add(entry);
            AtomicLong counter = switch (safeStatus.toLowerCase()) {
                case "passed" -> passedTestsExecuted;
                case "failed" -> failedTestsExecuted;
                case "skipped" -> skippedTestsExecuted;
                default -> {
                    Reporter.log("Unknown Cucumber test status: " + safeStatus + " for scenario: " + safeScenario,
                            LogLevel.WARN);
                    yield null;
                }
            };
            if (counter != null) {
                counter.incrementAndGet();
            }
            lastScenario.set(new CountedScenario(counter, entry, safeScenario));
            Reporter.log("Collected Cucumber test result: " + safeScenario + " - " + safeStatus, LogLevel.DEBUG);
        } catch (Exception e) {
            Reporter.log("Failed to collect Cucumber test result: " + scenarioName + " - " + e.getMessage(),
                    LogLevel.ERROR);
        }
    }

    private static String scenarioEntry(String name, String status) {
        return "Cucumber scenario '" + name + "' [" + status + "]";
    }

    @Override
    public void attemptIsRetried(ITestResult result) {
        CountedScenario scenario = lastScenario.get();
        lastScenario.remove();
        if (scenario == null || !isCucumberTest(result)) {
            return; // TestNG marks its own results, and they are counted at the end
        }
        totalTestsExecuted.decrementAndGet();
        if (scenario.counter() != null) {
            scenario.counter().decrementAndGet();
        }
        synchronized (executedTests) {
            int place = executedTests.lastIndexOf(scenario.entry());
            if (place >= 0) {
                executedTests.set(place, scenarioEntry(scenario.name(), "RETRIED"));
            }
        }
    }

    private Set<ITestResult> getAllFailedResults() {
        return new HashSet<>(allFailedResults);
    }

    private long getTotalExecutionTime() {
        if (executionStartTime == 0) {
            return 0;
        }
        return System.currentTimeMillis() - executionStartTime;
    }

    /**
     * Sends execution completion notifications.
     * 
     * @return true if notifications were sent successfully
     */
    public boolean sendExecutionCompletionNotifications() {
        if (!isNotificationSystemEnabled()) {
            return false;
        }
        try {
            ensureNotificationSystemInitialized();

            if (config == null || !config.isNotificationEnabled()) {
                Reporter.log("Notifications are disabled. Skipping notification sending.", LogLevel.DEBUG);
                return false;
            }
            if (totalTestsExecuted.get() == 0) {
                Reporter.log("No tests executed. Skipping notification sending.", LogLevel.DEBUG);
                return false;
            }

            boolean shouldSendNotification = false;
            String notificationReason = "";

            if (failedTestsExecuted.get() > 0 && config.shouldSendOnFailure()) {
                shouldSendNotification = true;
                notificationReason = "Test failures detected";
            }
            if (exceedsFailureThreshold()) {
                shouldSendNotification = true;
                notificationReason = "Failure rate (" + String.format("%.1f%%", getFailureRate()) +
                        "%) exceeds threshold (" + config.getFailureThreshold() + "%)";
            }
            if (config.shouldSendOnCompletion()) {
                shouldSendNotification = true;
                notificationReason = "Test execution completed";
            }
            if (!shouldSendNotification) {
                Reporter.log("No notification criteria met. Skipping execution completion notification.",
                        LogLevel.DEBUG);
                return false;
            }

            Reporter.log("Sending execution completion notification: " + notificationReason, LogLevel.INFO_BLUE);

            TestResultSummary summary = summarize();

            String subject = generateEmailSubject(summary);
            String emailBody = summary.generateHtmlEmailBody();
            String slackMessage = summary.generateSummaryMessage();

            boolean notificationsSent = sender.sendNotifications(subject, emailBody, slackMessage);

            if (notificationsSent) {
                Reporter.log("Execution completion notifications sent successfully", LogLevel.INFO_GREEN);
            } else {
                Reporter.log("No execution completion notifications were sent (channels unconfigured or skipped)", LogLevel.DEBUG);
            }
            return notificationsSent;

        } catch (Exception e) {
            Reporter.log("Failed to send execution completion notifications: " + e.getMessage(), LogLevel.ERROR);
            return false;
        }
    }

    TestResultSummary summarize() {
        return new TestResultSummary(
                totalTestsExecuted.get(),
                passedTestsExecuted.get(),
                failedTestsExecuted.get(),
                skippedTestsExecuted.get(),
                getTotalExecutionTime(),
                getAllFailedResults(), executedTests, System.getProperty("ellithium.suite.name", "Test Suite"));
    }

    private String formatTestResult(ITestResult result, String suiteName, String status) {
        if (result == null) {
            return suiteName + " :: UnknownClass :: unknownTest [" + status + "]";
        }
        String className = result.getTestClass() == null ? "UnknownClass" : result.getTestClass().getName();
        String testName = result.getName() == null ? "unknownTest" : result.getName();
        return suiteName + " :: " + className + " :: " + testName + " [" + status + "]";
    }

    /**
     * Builds an unambiguous subject line.
     */
    String generateEmailSubject(TestResultSummary summary) {
        try {
            String prefix = config != null ? config.getEmailSubjectPrefix() : "[Test-Execution]";
            long failed = summary.getFailedTests();
            long passed = summary.getPassedTests();
            long skipped = summary.getSkippedTests();
            long total = summary.getTotalTests();
            boolean isFailed = failed > 0;
            String status = isFailed ? "FAILED" : "PASSED";

            // Lead with whichever count matches the status word
            StringBuilder counts = new StringBuilder();
            if (isFailed) {
                counts.append(failed).append(" failed, ").append(passed).append(" passed");
            } else {
                counts.append(passed).append(" passed, ").append(failed).append(" failed");
            }
            if (skipped > 0) {
                counts.append(", ").append(skipped).append(" skipped");
            }
            counts.append(" of ").append(total);

            return prefix + " [" + summary.getSuiteName() + "] - Test Execution - " + status + " (" + counts + ")";
        } catch (Exception e) {
            Reporter.log("Failed to generate email subject: " + e.getMessage(), LogLevel.ERROR);
            return "Ellithium Test Results";
        }
    }

    /**
     * Determines if a test result should be excluded from TestNG counting.
     * This prevents double counting when both TestNG and Cucumber listeners are
     * active.
     */
    public boolean shouldExcludeFromTestNGCounting(ITestResult result) {
        if (result == null) {
            return false;
        }
        try {
            return isCucumberTestByName(result) ||
                    isCucumberTestByClass(result) ||
                    isCucumberTestByAnnotation(result);
        } catch (Exception e) {
            Reporter.log("Failed to determine if test should be excluded: " + e.getMessage(), LogLevel.ERROR);
            return false;
        }
    }

    @Override
    public boolean isCucumberTest(ITestResult result) {
        return shouldExcludeFromTestNGCounting(result);
    }

    private boolean isCucumberTestByName(ITestResult result) {
        if (result == null) return false;
        String testName = result.getName();
        return testName != null && testName.equals("runScenario");
    }

    private boolean isCucumberTestByClass(ITestResult result) {
        if (result == null || result.getTestClass() == null) {
            return false;
        }
        Class<?> realClass = result.getTestClass().getRealClass();
        for (Class<?> c = realClass; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c.getName().equals("io.cucumber.testng.AbstractTestNGCucumberTests")) {
                return true;
            }
        }
        return false;
    }

    private boolean isCucumberTestByAnnotation(ITestResult result) {
        if (result == null || result.getMethod() == null || result.getMethod().getConstructorOrMethod() == null) {
            return false;
        }
        try {
            Method method = result.getMethod().getConstructorOrMethod().getMethod();
            if (method != null) {
                return hasCucumberAnnotation(method);
            }
        } catch (Exception e) {
            Reporter.log("Failed to check Cucumber annotations: " + e.getMessage(), LogLevel.DEBUG);
        }
        return false;
    }

    private boolean hasCucumberAnnotation(Method method) {
        if (method == null) return false;
        try {
            return method.isAnnotationPresent(io.cucumber.java.en.Given.class) ||
                    method.isAnnotationPresent(io.cucumber.java.en.When.class) ||
                    method.isAnnotationPresent(io.cucumber.java.en.Then.class) ||
                    method.isAnnotationPresent(io.cucumber.java.en.And.class) ||
                    method.isAnnotationPresent(io.cucumber.java.en.But.class);
        } catch (Exception e) {
            return false;
        }
    }

    double getFailureRate() {
        long total = totalTestsExecuted.get();
        if (total == 0) {
            return 0.0;
        }
        return (double) failedTestsExecuted.get() / total * 100;
    }

    boolean exceedsFailureThreshold() {
        if (config == null) {
            return false;
        }
        return getFailureRate() > config.getFailureThreshold();
    }
}

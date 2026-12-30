package Ellithium.core.execution.listener;

import Ellithium.config.management.GeneralHandler;
import Ellithium.core.ai.reporting.AIHealingReporter;
import Ellithium.core.driver.DriverConfiguration;
import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.logging.Logger;
import Ellithium.core.recording.internal.VideoRecordingManager;
import Ellithium.core.reporting.Reporter;
import Ellithium.core.reporting.notification.TestResultCollectorManager;
import Ellithium.Utilities.interactions.ScreenRecorderActions;
import io.cucumber.plugin.event.*;
import io.qameta.allure.Allure;
import io.qameta.allure.cucumber8jvm.AllureCucumber8Jvm;
import Ellithium.core.execution.events.TestLifecycleEventBus;
import org.apache.logging.log4j.ThreadContext;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static Ellithium.config.management.GeneralHandler.testFailed;
import static Ellithium.core.reporting.internal.Colors.*;

/**
 * Cucumber listener that integrates with the Ellithium framework.
 * Extends AllureCucumber8Jvm (Cucumber 8 / messages 34) for Allure reporting integration.
 * Handles video recording starting from first step (when driver is available).
 */
public class CucumberListener extends AllureCucumber8Jvm {

    /**
     * Thread-local storage for scenario context
     */
    private static final ThreadLocal<ScenarioContext> scenarioContext = new ThreadLocal<>();

    /**
     * Maps scenario URI+Line to Recording ID for tracking across parallel execution
     */
    private static final Map<String, String> scenarioToRecordingId = new ConcurrentHashMap<>();

    /**
     * Inner class to hold scenario-specific context
     */
    private static class ScenarioContext {
        private String scenarioName;
        private String scenarioId;
        private String recordingId;
        private File failedScreenShot;
        private Boolean paramAdded;
        private Long scenarioStartTime;
        private String scenarioStatus;
        private int totalSteps;
        private int currentStepIndex;
        private boolean recordingStarted;

        public ScenarioContext(String scenarioName, String scenarioId, int totalSteps) {
            this.scenarioName = scenarioName;
            this.scenarioId = scenarioId;
            this.totalSteps = totalSteps;
            this.paramAdded = false;
            this.scenarioStartTime = System.currentTimeMillis();
            this.scenarioStatus = "UNKNOWN";
            this.currentStepIndex = 0;
            this.recordingStarted = false;
        }
    }

    @Override
    public void setEventPublisher(EventPublisher publisher) {
        publisher.registerHandlerFor(TestCaseStarted.class, this::testStartedHandler);
        publisher.registerHandlerFor(TestStepStarted.class, this::stepStartedHandler);
        publisher.registerHandlerFor(TestStepFinished.class, this::stepFinishedHandler);
        publisher.registerHandlerFor(TestCaseFinished.class, this::testFinishedHandler);
        publisher.registerHandlerFor(TestRunFinished.class, this::testRunFinishedHandler);
        super.setEventPublisher(publisher);
    }

    /**
     * Handles scenario start - initializes context and counts steps
     */
    private void testStartedHandler(TestCaseStarted event) {
        Reporter.flushPendingStep();
        String existingSuite = System.getProperty("ellithium.suite.name");
        if (existingSuite == null || existingSuite.isBlank() || "UnknownSuite".equalsIgnoreCase(existingSuite)) {
            try {
                String uriStr = event.getTestCase().getUri().toString();
                int slash = Math.max(uriStr.lastIndexOf('/'), uriStr.lastIndexOf('\\'));
                String feat = (slash >= 0 && slash < uriStr.length() - 1) ? uriStr.substring(slash + 1) : uriStr;
                if (feat.endsWith(".feature")) feat = feat.substring(0, feat.length() - ".feature".length());
                if (!feat.isBlank()) {
                    System.setProperty("ellithium.suite.name", feat);
                }
            } catch (Exception ignored) {}
        }
        String name = event.getTestCase().getName();
        String scenarioId = getScenarioIdentifier(event.getTestCase());
        ThreadContext.put("testIdentifier", scenarioId);
        ThreadContext.put("testName", name);
        Logger.clearLogsForTest(scenarioId);
        List<TestStep> allSteps = event.getTestCase().getTestSteps();
        int totalSteps = (int) allSteps.stream()
                .filter(step -> step instanceof PickleStepTestStep)
                .count();
        ScenarioContext context = new ScenarioContext(name, scenarioId, totalSteps);
        scenarioContext.set(context);
        TestLifecycleEventBus.getInstance().publishTestStarted(scenarioId, name);
        String recordingId = VideoRecordingManager.getRecordingIdForTest(scenarioId);
        if (recordingId != null) {
            context.recordingId = recordingId;
            context.recordingStarted = true;
            scenarioToRecordingId.put(scenarioId, recordingId);
        }
        Logger.info(CYAN + "[START] " + BLUE + "Scenario " + name + " (Steps: " + totalSteps + ") [START]" + RESET);
    }

    /**
     * Handles step start - starts recording on first step if not yet started
     */
    private void stepStartedHandler(TestStepStarted event) {
        Reporter.flushPendingStep();
        if (!(event.getTestStep() instanceof PickleStepTestStep pickleStep)) {
            return;
        }
        try {   // the heal report names the step a heal happened in
            Ellithium.core.ai.reporting.BddStepContext.set(pickleStep.getStep().getKeyword() + pickleStep.getStep().getText());
        } catch (RuntimeException ignored) {
        }
        ScenarioContext context = scenarioContext.get();
        if (context == null) {
            return;
        }
        context.currentStepIndex++;
        if (context.currentStepIndex == 1 && !context.recordingStarted) {
            startRecordingIfPossible(context);
        }
    }

    /**
     * Attempts to start recording if driver is available and conditions are met
     */
    private void startRecordingIfPossible(ScenarioContext context) {
        String recordingId = VideoRecordingManager.prepareRecording(context.scenarioName, context.scenarioId);
        if (recordingId != null) {
            if (!context.recordingStarted) {
                context.recordingId = recordingId;
                context.recordingStarted = true;
                scenarioToRecordingId.put(context.scenarioId, recordingId);
                Logger.info(GREEN + "Video recording started for scenario: " + context.scenarioName + RESET);
            }
        } else {
            boolean driverExecution = (DriverFactory.getCurrentDriver() != null);
            DriverConfiguration driverConfiguration = DriverFactory.getCurrentDriverConfiguration();
            boolean isNotMobileCloud = (driverConfiguration != (null)) && (!driverConfiguration.isMobileCloud());
            if (!driverExecution) {
                Logger.debug(YELLOW + "Video recording skipped: No active driver");
            } else if (!isNotMobileCloud) {
                Logger.debug(YELLOW
                        + "Video recording skipped: Recording not available when testing mobile on cloud, it's handled by provider"
                        + RESET);
            } else {
                Logger.debug(YELLOW + "Video recording skipped: Headless mode enabled");
            }
        }
    }

    /**
     * Handles step finish - captures screenshots on failure and stops recording on
     * last step
     */
    private void stepFinishedHandler(TestStepFinished event) {
        Reporter.flushPendingStep();
        if (!(event.getTestStep() instanceof PickleStepTestStep)) {
            return;
        }
        ScenarioContext context = scenarioContext.get();
        if (context == null) {
            return;
        }
        Status stepStatus = event.getResult().getStatus();
        boolean shouldCapture = isShouldCapture();
        if (shouldCapture && stepStatus == Status.FAILED) {
            handleStepFailure(event, context);
        } else {
            if (stepStatus == Status.SKIPPED) {
                handleStepSuccess(io.qameta.allure.model.Status.SKIPPED);
            } else {
                handleStepSuccess(io.qameta.allure.model.Status.PASSED);
            }
        }
        if (!context.paramAdded) {
            Reporter.addParams(GeneralHandler.getParameters());
            context.paramAdded = true;
        }
        Reporter.flushPendingStep();
    }

    private static boolean hasActiveDriver() {
        return DriverFactory.getCurrentDriver() != null;
    }

    private static boolean isShouldCapture() {
        return hasActiveDriver();
    }

    /**
     * Handles scenario finish - ensures recording is stopped and collects results
     */
    private void testFinishedHandler(TestCaseFinished event) {
        Ellithium.core.ai.reporting.BddStepContext.clear();
        Reporter.flushPendingStep();
        String scenarioName = event.getTestCase().getName();
        ScenarioContext context = scenarioContext.get();
        if (context == null) {
            Logger.warn(YELLOW + "Scenario context is null in testFinishedHandler" + RESET);
            return;
        }
        long scenarioExecutionTime = System.currentTimeMillis() - context.scenarioStartTime;
        String status = event.getResult().getStatus().name();
        context.scenarioStatus = status;
        switch (event.getResult().getStatus()) {
            case PASSED -> {
                Logger.info(GREEN + "[PASSED] Scenario " + scenarioName + " [PASSED]" + RESET);
                TestLifecycleEventBus.getInstance().publishTestPassed(context.scenarioId, scenarioName, scenarioExecutionTime);
            }
            case FAILED -> {
                Logger.info(RED + "[FAILED] Scenario " + scenarioName + " [FAILED]" + RESET);
                TestLifecycleEventBus.getInstance().publishTestFailed(context.scenarioId, scenarioName, event.getResult().getError(), scenarioExecutionTime);
            }
            case SKIPPED -> {
                Logger.info(YELLOW + "[SKIPPED] Scenario " + scenarioName + " [SKIPPED]" + RESET);
                TestLifecycleEventBus.getInstance().publishTestSkipped(context.scenarioId, scenarioName, event.getResult().getError());
            }
            default -> {
                Logger.info(YELLOW + "[" + status + "] Scenario " + scenarioName + " [" + status + "]" + RESET);
                TestLifecycleEventBus.getInstance().publishTestSkipped(context.scenarioId, scenarioName, event.getResult().getError());
            }
        }
        if (context.recordingStarted || VideoRecordingManager.isRecordingActiveForTest(context.scenarioId)) {
            stopRecording(context);
        }
        try {
            TestResultCollectorManager.getInstance().getTestResultCollector()
                    .collectCucumberTestResult(scenarioName, status, scenarioExecutionTime);
            Logger.debug(YELLOW + "Cucumber scenario result collected: " + scenarioName + " - " + status + RESET);
        } catch (Exception e) {
            Logger.warn(YELLOW + "Failed to collect Cucumber test result: " + e.getMessage() + RESET);
        }
        ThreadContext.put("testName", "Ellithium");
        ThreadContext.remove("testIdentifier");
        Logger.clearLogsForTest(context.scenarioId);
        scenarioContext.remove();
        Reporter.flushPendingStep();
    }

    /**
     * Handles test run completion - final cleanup
     */
    private void testRunFinishedHandler(TestRunFinished event) {
        TestLifecycleEventBus.getInstance().publishSuiteFinished("CucumberRun");
        if (!scenarioToRecordingId.isEmpty()) {
            Logger.info(VideoRecordingManager.getDiagnosticInfo());
        }
        scenarioToRecordingId.clear();
        int active = ScreenRecorderActions.pendingCompilations();
        if (active > 0) {
            Logger.info("Awaiting background video compilation (" + active + " videos in progress)...");
            ScreenRecorderActions.awaitPendingCompilations(60, java.util.concurrent.TimeUnit.SECONDS);
        }
        try {
            VideoRecordingManager.forceCleanupAll();
            Logger.info(GREEN + "Video recording resources cleaned up after test run completion" + RESET);
        } catch (Exception e) {
            Logger.warn(YELLOW + "Failed to cleanup video recording resources: " + e.getMessage() + RESET);
            Logger.logException(e);
        }
        try {
            Ellithium.core.ai.healing.EnsembleHealer.shutdown();
            AIHealingReporter.generateReport();
        } catch (Exception e) {
            Logger.warn(YELLOW + "Failed to finalize AI healing (shutdown/report): " + e.getMessage() + RESET);
        }
    }

    /**
     * Handles step failure - captures screenshot and updates Allure
     */
    private void handleStepFailure(TestStepFinished event, ScenarioContext context) {
        Reporter.flushPendingStep();
        String driverName = DriverFactory.getCurrentDriverConfiguration().getDriverType().getName();
        Reporter.setStepStatus(event.getTestStep().getId().toString(),
                io.qameta.allure.model.Status.FAILED);
        context.failedScreenShot = testFailed(
                driverName,
                context.scenarioName);
        Allure.getLifecycle().updateTest(stepResult -> {
            if (context.failedScreenShot != null) {
                String description = driverName +
                        " - " + context.scenarioName + " - FAILED";
                Reporter.attachScreenshotToReport(
                        context.failedScreenShot,
                        context.scenarioName,
                        description);
                context.failedScreenShot = null;
            }
            Reporter.flushPendingStep();
            GeneralHandler.addAttachments();
            stepResult.setStatus(io.qameta.allure.model.Status.FAILED);
        });
    }

    /**
     * Handles step success - updates Allure status
     */
    private void handleStepSuccess(io.qameta.allure.model.Status status) {
        Allure.getLifecycle().updateTest(stepResult -> {
            Reporter.flushPendingStep();
            GeneralHandler.addAttachments();
            stepResult.setStatus(status);
        });
    }

    /**
     * Stops recording using VideoRecordingManager (which handles attachment
     * automatically)
     */
    private void stopRecording(ScenarioContext context) {
        if (context.recordingId == null) {
            Logger.debug(YELLOW + "No recording ID, skipping video stop" + RESET);
            return;
        }
        try {
            String recordingStatus = context.scenarioStatus;
            if ("UNKNOWN".equals(recordingStatus)) {
                recordingStatus = "PASSED";
            }
            String videoPath = VideoRecordingManager.stopRecordingById(
                    context.recordingId,
                    recordingStatus);
            if (videoPath != null) {
                Logger.debug(
                        GREEN + "Video recording stopped and attached for scenario: " + context.scenarioName + RESET);
            } else {
                Logger.warn(YELLOW + "Failed to stop video recording (no video path returned)" + RESET);
            }
            scenarioToRecordingId.remove(context.scenarioId);
            context.recordingStarted = false;
        } catch (Exception e) {
            Logger.error(RED + "Failed to stop recording: " + e.getMessage() + RESET);
            Logger.logException(e);
            tryFallbackStop(context);
        }
    }

    /**
     * Tries fallback methods to stop recording if primary method fails
     */
    private void tryFallbackStop(ScenarioContext context) {
        try {
            Logger.debug(GREEN + "Trying fallback recording stop methods" + RESET);
            String mappedRecordingId = scenarioToRecordingId.get(context.scenarioId);
            if (mappedRecordingId != null) {
                VideoRecordingManager.stopRecordingById(mappedRecordingId, context.scenarioStatus);
                scenarioToRecordingId.remove(context.scenarioId);
                Logger.info(GREEN + "Recording stopped using mapped ID fallback" + RESET);
            } else {
                VideoRecordingManager.stopRecordingForCurrentThread(context.scenarioStatus);
                Logger.info(GREEN + "Recording stopped using thread fallback" + RESET);
            }
        } catch (Exception e2) {
            Logger.error(RED + "All fallback methods failed: " + e2.getMessage());
        }
    }

    /**
     * Generates a unique identifier for a scenario.
     * Uses URI and line number to ensure uniqueness even with parallel execution.
     */
    private String getScenarioIdentifier(TestCase testCase) {
        String uri = testCase.getUri().toString();
        int line = testCase.hashCode();
        String name = testCase.getName().replaceAll("[^a-zA-Z0-9]", "_");
        return uri + ":" + line + ":" + name + ":" + UUID.randomUUID();
    }
}
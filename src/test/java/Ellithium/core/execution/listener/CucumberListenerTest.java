package Ellithium.core.execution.listener;

import io.cucumber.plugin.event.*;
import org.apache.logging.log4j.ThreadContext;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class CucumberListenerTest {

    private CucumberListener listener;

    @BeforeMethod
    public void setup() {
        listener = new CucumberListener();
        ThreadContext.clearAll();
    }

    @AfterMethod
    public void cleanup() {
        ThreadContext.clearAll();
    }

    @Test
    public void setEventPublisher_registersAllEventHandlers() {
        EventPublisher mockPublisher = mock(EventPublisher.class);
        listener.setEventPublisher(mockPublisher);

        verify(mockPublisher, atLeastOnce()).registerHandlerFor(eq(TestCaseStarted.class), any());
        verify(mockPublisher, atLeastOnce()).registerHandlerFor(eq(TestStepStarted.class), any());
        verify(mockPublisher, atLeastOnce()).registerHandlerFor(eq(TestStepFinished.class), any());
        verify(mockPublisher, atLeastOnce()).registerHandlerFor(eq(TestCaseFinished.class), any());
        verify(mockPublisher, atLeastOnce()).registerHandlerFor(eq(TestRunFinished.class), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testLifecycle_startedAndFinishedEvents_manageThreadContext() {
        EventPublisher mockPublisher = mock(EventPublisher.class);
        List<io.cucumber.plugin.event.EventHandler<?>> handlers = new ArrayList<>();
        doAnswer(invocation -> {
            handlers.add(invocation.getArgument(1));
            return null;
        }).when(mockPublisher).registerHandlerFor(any(), any());

        listener.setEventPublisher(mockPublisher);

        TestCase mockTestCase = mock(TestCase.class);
        when(mockTestCase.getName()).thenReturn("User logs in successfully");
        when(mockTestCase.getUri()).thenReturn(URI.create("classpath:features/login.feature"));
        when(mockTestCase.getLine()).thenReturn(10);
        when(mockTestCase.getTestSteps()).thenReturn(Collections.emptyList());

        TestCaseStarted startEvent = new TestCaseStarted(Instant.now(), mockTestCase);
        
        // Handler index 0 is CucumberListener::testStartedHandler
        ((EventHandler<TestCaseStarted>) handlers.get(0)).receive(startEvent);

        Assert.assertEquals(ThreadContext.get("testName"), "User logs in successfully");
        Assert.assertNotNull(ThreadContext.get("testIdentifier"));

        // Handler index 3 is CucumberListener::testFinishedHandler
        Result mockResult = new Result(Status.PASSED, Duration.ofMillis(120), null);
        TestCaseFinished finishEvent = new TestCaseFinished(Instant.now(), mockTestCase, mockResult);
        ((EventHandler<TestCaseFinished>) handlers.get(3)).receive(finishEvent);

        Assert.assertEquals(ThreadContext.get("testName"), "Ellithium");
        Assert.assertNull(ThreadContext.get("testIdentifier"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aFailedStepOnAPhoneLeavesItsElementTree() throws Exception {
        EventPublisher publisher = mock(EventPublisher.class);
        List<EventHandler<?>> handlers = new ArrayList<>();
        doAnswer(invocation -> handlers.add(invocation.getArgument(1))).when(publisher).registerHandlerFor(any(), any());
        listener.setEventPublisher(publisher);
        TestCase scenario = mock(TestCase.class);
        when(scenario.getName()).thenReturn("Is the \"cart\" open?");
        when(scenario.getUri()).thenReturn(URI.create("classpath:features/cart.feature"));
        when(scenario.getTestSteps()).thenReturn(Collections.emptyList());
        PickleStepTestStep step = mock(PickleStepTestStep.class);
        when(step.getId()).thenReturn(java.util.UUID.randomUUID());
        io.appium.java_client.android.AndroidDriver driver = mock(io.appium.java_client.android.AndroidDriver.class);
        when(driver.getPageSource()).thenReturn("<hierarchy><android.widget.Button text=\"Cart\"/></hierarchy>");
        Ellithium.core.driver.DriverFactory.adoptCurrentThread(driver, new Ellithium.core.driver.DriverConfiguration(
                Ellithium.core.driver.MobileDriverType.Android, Ellithium.core.driver.HeadlessMode.False, null, false));
        String running = Ellithium.core.ai.HealingTelemetryStore.getCurrentTest();
        Ellithium.core.ai.HealingTelemetryStore.clearCurrentTest(); // as in a run that Cucumber starts without TestNG
        try {
            ((EventHandler<TestCaseStarted>) handlers.get(0)).receive(new TestCaseStarted(Instant.now(), scenario));
            Result failed = new Result(Status.FAILED, Duration.ofMillis(5), new AssertionError("no cart"));
            ((EventHandler<TestStepFinished>) handlers.get(2)).receive(new TestStepFinished(Instant.now(), scenario, step, failed));
        } finally {
            Ellithium.core.ai.HealingTelemetryStore.setCurrentTest(running);
            Ellithium.core.driver.DriverFactory.quitDriver();
        }
        java.nio.file.Path folder = java.nio.file.Path.of(Ellithium.config.management.ConfigContext.getFailedScreenShotPath());
        try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(folder)) {
            List<java.nio.file.Path> trees = files.filter(file -> file.getFileName().toString().startsWith("ANDROID-Is the _cart_ open_-")).toList();
            Assert.assertEquals(trees.size(), 1, trees.toString());
            String tree = java.nio.file.Files.readString(trees.getFirst());
            java.nio.file.Files.delete(trees.getFirst());
            Assert.assertTrue(tree.contains("\"testId\":\"Is the \\\"cart\\\" open?\""), tree);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testRunFinishedHandler_cleansUpWithoutThrowing() {
        EventPublisher mockPublisher = mock(EventPublisher.class);
        List<io.cucumber.plugin.event.EventHandler<?>> handlers = new ArrayList<>();
        doAnswer(invocation -> {
            handlers.add(invocation.getArgument(1));
            return null;
        }).when(mockPublisher).registerHandlerFor(any(), any());

        listener.setEventPublisher(mockPublisher);

        TestRunFinished runFinished = new TestRunFinished(Instant.now(), new Result(Status.PASSED, Duration.ofSeconds(1), null));

        // Handler index 4 is CucumberListener::testRunFinishedHandler
        ((EventHandler<TestRunFinished>) handlers.get(4)).receive(runFinished);
    }
}

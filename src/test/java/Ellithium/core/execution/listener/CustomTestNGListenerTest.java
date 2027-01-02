package Ellithium.core.execution.listener;

import Ellithium.core.reporting.internal.RunReport;
import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.execution.Analyzer.RetryAnalyzer;
import Ellithium.core.execution.context.TestContext;
import org.mockito.Mockito;
import org.testng.*;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import org.testng.annotations.ITestAnnotation;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.*;

public class CustomTestNGListenerTest {

    private CustomTestNGListener listener;

    @BeforeMethod
    public void setUp() {
        // with a summary of its own, so that the played results do not end up in the one of this run
        listener = new CustomTestNGListener(new RunReport.Summary(Path.of("target", "listener-test", "run-summary.json")));
    }

    @AfterMethod
    public void tearDown() {
        HealingTelemetryStore.clearCurrentTest();
        System.clearProperty("ellithium.suite.name");
    }

    @Test
    public void testTransform_setsRetryAnalyzer() {
        ITestAnnotation annotation = mock(ITestAnnotation.class);
        listener.transform(annotation, null, null, null);
        verify(annotation).setRetryAnalyzer(RetryAnalyzer.class);
    }

    @Test
    public void testOnExecutionStartAndFinish() {
        listener.onExecutionStart();
        Assert.assertTrue(Ellithium.config.management.ConfigContext.isOnExecution());

        listener.onExecutionFinish();
        Assert.assertFalse(Ellithium.config.management.ConfigContext.isOnExecution());
    }

    @Test
    public void testOnStartAndFinishTestContext() {
        ITestContext context = (ITestContext) java.lang.reflect.Proxy.newProxyInstance(
                ITestContext.class.getClassLoader(),
                new Class<?>[]{ITestContext.class},
                (proxy, method, args) -> "getName".equals(method.getName()) ? "UnitContext" : null
        );

        listener.onStart(context);
        listener.onFinish(context);
    }

    @Test
    public void testHookableRun_bindsScopedValueTestContext() {
        IHookCallBack callBack = mock(IHookCallBack.class);
        ITestResult result = mock(ITestResult.class);
        when(result.getName()).thenReturn("myTestMethod");

        IClass mockClass = mock(IClass.class);
        when(result.getTestClass()).thenReturn(mockClass);
        when(mockClass.getName()).thenReturn("com.example.TestClass");

        AtomicBoolean verifiedInsideScope = new AtomicBoolean(false);

        doAnswer(inv -> {
            Assert.assertNotNull(TestContext.current());
            Assert.assertEquals(TestContext.testName(), "myTestMethod");
            Assert.assertTrue(TestContext.testId().contains("myTestMethod"));
            verifiedInsideScope.set(true);
            return null;
        }).when(callBack).runTestMethod(result);

        listener.run(callBack, result);
        Assert.assertTrue(verifiedInsideScope.get());
    }

    @Test
    public void testTestLifecycleCallbacks() {
        ITestResult result = mock(ITestResult.class);
        when(result.getName()).thenReturn("sampleTest");
        IClass mockClass = mock(IClass.class);
        when(result.getTestClass()).thenReturn(mockClass);
        when(mockClass.getName()).thenReturn("com.example.SampleTest");

        // onTestStart
        listener.onTestStart(result);
        Assert.assertEquals(org.apache.logging.log4j.ThreadContext.get("testIdentifier"), "com.example.SampleTest.sampleTest");
        Assert.assertEquals(org.apache.logging.log4j.ThreadContext.get("testName"), "sampleTest");

        // onTestSuccess
        listener.onTestSuccess(result);
        Assert.assertNull(org.apache.logging.log4j.ThreadContext.get("testIdentifier"));
        Assert.assertEquals(org.apache.logging.log4j.ThreadContext.get("testName"), "Ellithium");

        // onTestSkipped
        listener.onTestStart(result);
        listener.onTestSkipped(result);
        Assert.assertNull(org.apache.logging.log4j.ThreadContext.get("testIdentifier"));

        // onTestFailure
        listener.onTestStart(result);
        listener.onTestFailure(result);
        Assert.assertNull(org.apache.logging.log4j.ThreadContext.get("testIdentifier"));
    }

    /** The result of the test stays as it is, whatever happens while the tree is read. */
    @Test
    public void aFailedTestOnAPhoneLeavesItsElementTree() throws Exception {
        ITestResult result = mock(ITestResult.class);
        IClass testClass = mock(IClass.class);
        when(testClass.getName()).thenReturn("com.example.CartTest");
        when(result.getTestClass()).thenReturn(testClass);
        when(result.getName()).thenReturn("addsToCart");
        when(result.getStatus()).thenReturn(ITestResult.FAILURE);
        ITestNGMethod method = mock(ITestNGMethod.class);
        when(method.getMethodName()).thenReturn("addsToCart");
        IInvokedMethod invoked = mock(IInvokedMethod.class);
        when(invoked.isTestMethod()).thenReturn(true);
        when(invoked.getTestMethod()).thenReturn(method);
        io.appium.java_client.android.AndroidDriver driver = mock(io.appium.java_client.android.AndroidDriver.class);
        when(driver.getPageSource()).thenReturn("<hierarchy><android.widget.EditText password=\"true\" text=\"Hunter2!\"/></hierarchy>")
                .thenThrow(new org.openqa.selenium.NoSuchSessionException("the session is gone"));
        Ellithium.core.driver.DriverFactory.adoptCurrentThread(driver, new Ellithium.core.driver.DriverConfiguration(
                Ellithium.core.driver.MobileDriverType.Android, Ellithium.core.driver.HeadlessMode.False, null, false));
        Path folder = Path.of(Ellithium.config.management.ConfigContext.getFailedScreenShotPath());
        try {
            listener.onTestStart(result);
            listener.afterInvocation(invoked, result);
            listener.afterInvocation(invoked, result);
            verify(result, never()).setStatus(anyInt());
            verify(result, never()).setThrowable(any());
            try (java.util.stream.Stream<Path> files = java.nio.file.Files.list(folder)) {
                List<Path> trees = files.filter(file -> file.getFileName().toString().matches("ANDROID-addsToCart-.*[.]xml")).toList();
                Assert.assertEquals(trees.size(), 1, trees.toString());
                String tree = java.nio.file.Files.readString(trees.getFirst());
                java.nio.file.Files.delete(trees.getFirst());
                Assert.assertTrue(tree.contains("\"testId\":\"com.example.CartTest.addsToCart\""), tree);
                Assert.assertFalse(tree.contains("Hunter2"), tree);
            }
        } finally {
            Ellithium.core.driver.DriverFactory.quitDriver();
        }
    }

    /** Maven's rehearsal reports every test as passed, without running one. */
    @Test
    public void aRehearsalIsNotReported() throws Exception {
        java.nio.file.Path results = java.nio.file.Files.createTempDirectory("allure-results");
        String before = System.getProperty("allure.results.directory");
        boolean onExecution = Ellithium.config.management.ConfigContext.isOnExecution();
        ITestResult result = mock(ITestResult.class);
        when(result.getName()).thenReturn("rehearsed");
        org.apache.logging.log4j.ThreadContext.remove("testIdentifier");
        System.setProperty("allure.results.directory", results.toString());
        System.setProperty("testng.mode.dryrun", "true");
        try {
            Ellithium.config.management.ConfigContext.setOnExecution(false);
            listener.onExecutionStart();
            Assert.assertFalse(Ellithium.config.management.ConfigContext.isOnExecution());
            listener.onTestStart(result);
            Assert.assertNull(org.apache.logging.log4j.ThreadContext.get("testIdentifier"));
            listener.onTestSuccess(result);
            listener.onExecutionFinish();
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(results)) {
                Assert.assertEquals(files.count(), 0, "no environment files either");
            }
        } finally {
            System.clearProperty("testng.mode.dryrun");
            if (before == null) System.clearProperty("allure.results.directory");
            else System.setProperty("allure.results.directory", before);
            Ellithium.config.management.ConfigContext.setOnExecution(onExecution);
        }
    }

    @Test
    public void testMethodInterceptor() {
        IMethodInstance m1 = mock(IMethodInstance.class);
        ITestNGMethod ngm1 = mock(ITestNGMethod.class);
        when(m1.getMethod()).thenReturn(ngm1);
        when(ngm1.getMethodName()).thenReturn("testA");

        IMethodInstance m2 = mock(IMethodInstance.class);
        ITestNGMethod ngm2 = mock(ITestNGMethod.class);
        when(m2.getMethod()).thenReturn(ngm2);
        when(ngm2.getMethodName()).thenReturn("testB");

        List<IMethodInstance> list = List.of(m1, m2);
        List<IMethodInstance> result = listener.intercept(list, mock(ITestContext.class));
        Assert.assertEquals(result.size(), 2);

        // Null / single item fast-path
        Assert.assertNull(listener.intercept(null, null));
        Assert.assertEquals(listener.intercept(List.of(m1), null).size(), 1);
    }
}

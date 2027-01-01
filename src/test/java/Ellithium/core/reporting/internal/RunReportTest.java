package Ellithium.core.reporting.internal;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.mockito.Mockito;
import org.openqa.selenium.WebDriver;
import org.testng.Assert;
import org.testng.ITestClass;
import org.testng.ITestResult;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class RunReportTest {

    private static ITestResult result(String name, Object... parameters) {
        ITestClass owner = Mockito.mock(ITestClass.class);
        Mockito.when(owner.getName()).thenReturn("shop.LoginTest");
        ITestResult result = Mockito.mock(ITestResult.class);
        Mockito.when(result.getTestClass()).thenReturn(owner);
        Mockito.when(result.getName()).thenReturn(name);
        Mockito.when(result.getParameters()).thenReturn(parameters);
        return result;
    }

    private static String id(Object... parameters) {
        return RunReport.testId(result("login", parameters));
    }

    @Test
    public void runId_isTheOneThatWasChosenOrANewOne() {
        Assert.assertEquals(RunReport.chooseRunId("build-42.1"), "build-42.1");
        Set<String> made = new HashSet<>();
        for (String unusable : new String[]{null, "", "a b", "../x", "x".repeat(81)}) {
            String id = RunReport.chooseRunId(unusable);
            Assert.assertTrue(id.matches("\\d{8}T\\d{6}Z-[0-9a-f]{6}"), id);
            made.add(id);
        }
        Assert.assertEquals(made.size(), 5);
        Assert.assertEquals(RunReport.runId(), RunReport.runId());
    }

    @Test
    public void testId_isReadableAndStable() {
        Assert.assertEquals(id(), "shop.LoginTest.login");
        // A fixed value: a change of the calculation would give every test of every user another id.
        Assert.assertEquals(id("test.user@example.com", 3, true), "shop.LoginTest.login#2fb6f932");
        Assert.assertEquals(id(new Object()), id(new Object()), "an object without a text of its own");
        Assert.assertEquals(id(Mockito.mock(WebDriver.class)), id(Mockito.mock(WebDriver.class)));
    }

    @Test
    public void testId_keepsDifferentParametersApartAndHidesThem() {
        Assert.assertNotEquals(id("a@example.com"), id("b@example.com"));
        Assert.assertNotEquals(id("ab", "c"), id("a", "bc"));
        Assert.assertNotEquals(id((Object) new int[]{1, 2}), id((Object) new int[]{1, 3}));
        Assert.assertNotEquals(id((Object) null), id("x"));
        Assert.assertFalse(id("my-password").contains("password"));
    }

    @Test
    public void testIdOf_translatesTheNameInsideTheRun() {
        RunReport.testStarted(result("pay", 7), "shop.LoginTest.pay_123");
        Assert.assertEquals(RunReport.testIdOf("shop.LoginTest.pay_123"), RunReport.testId(result("pay", 7)));
        Assert.assertEquals(RunReport.testIdOf("unknown"), "unknown");
        Assert.assertNull(RunReport.testIdOf(null));
    }

    private static final class Run {
        final Path file = Path.of("target", "run-report-test", UUID.randomUUID() + ".json");
        final RunReport.Summary summary = new RunReport.Summary(file);

        JsonObject read() throws IOException {
            return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        }
    }

    private static ITestResult retried(ITestResult result) {
        Mockito.when(result.wasRetried()).thenReturn(true);
        return result;
    }

    @Test
    public void summary_saysRunningUntilTheLastStepIsDone() throws IOException {
        Run run = new Run();
        run.summary.begin();
        JsonObject early = run.read();
        Assert.assertEquals(early.get("state").getAsString(), "running");
        Assert.assertTrue(early.get("finishedAt").isJsonNull());
        Assert.assertEquals(early.get("runId").getAsString(), RunReport.runId());
        run.summary.step("report", () -> { });
        Assert.assertEquals(run.read().get("state").getAsString(), "running");
        run.summary.finish();
        Assert.assertEquals(run.read().get("state").getAsString(), "finished");
    }

    @Test
    public void summary_aFailingStepDoesNotStopTheOthers() throws IOException {
        Run run = new Run();
        run.summary.begin();
        List<String> done = new ArrayList<>();
        run.summary.step("first", () -> { throw new IllegalStateException("no space left"); });
        run.summary.step("second", () -> { throw new NoClassDefFoundError("jakarta/mail/Session"); });
        run.summary.step("third", () -> done.add("third"));
        run.summary.finish();
        Assert.assertEquals(done, List.of("third"));
        StringBuilder steps = new StringBuilder();
        for (JsonElement step : run.read().getAsJsonArray("suiteEndSteps")) {
            JsonObject fields = step.getAsJsonObject();
            steps.append(fields.get("name").getAsString()).append('=').append(fields.get("ok").getAsBoolean()).append(' ');
        }
        Assert.assertEquals(steps.toString(), "first=false second=false third=true ");
        Assert.assertTrue(Files.readString(run.file).contains("no space left"));
    }

    @Test
    public void summary_countsATestOnceWithItsAttempts() throws IOException {
        Run run = new Run();
        run.summary.begin();
        run.summary.skipped(retried(result("flaky", "password-1")));
        run.summary.skipped(retried(result("flaky", "password-1")));
        run.summary.passed(result("flaky", "password-1"));
        ITestResult failed = result("pay");
        Mockito.when(failed.getThrowable()).thenReturn(new AssertionError("x".repeat(2000)));
        run.summary.failed(failed);
        run.summary.skipped(result("dependent"));
        run.summary.configurationFailed(result("setUp"));
        run.summary.finish();

        JsonObject out = run.read();
        Assert.assertEquals(out.getAsJsonObject("counts").toString().replaceAll(",\"heals.*", ""),
                "{\"tests\":3,\"passed\":1,\"failed\":1,\"skipped\":1,\"retriedAttempts\":2,\"configurationFailures\":1");
        JsonObject flaky = out.getAsJsonArray("tests").get(0).getAsJsonObject();
        Assert.assertEquals(flaky.get("attempts").getAsInt(), 3);
        Assert.assertEquals(flaky.get("status").getAsString(), "passed");
        Assert.assertEquals(flaky.get("id").getAsString(), RunReport.testId(result("flaky", "password-1")));
        String error = out.getAsJsonArray("tests").get(1).getAsJsonObject().get("error").getAsString();
        Assert.assertTrue(error.startsWith("java.lang.AssertionError") && error.length() < 600, error);
        Assert.assertFalse(Files.readString(run.file).contains("password-1"));
    }

    @Test
    public void summary_aSecondSuiteInTheSameProcessAddsItsTests() throws IOException {
        Run run = new Run();
        for (String test : new String[]{"one", "two"}) {
            run.summary.begin();
            run.summary.passed(result(test));
            run.summary.step("report", () -> { });
            run.summary.finish();
        }
        Assert.assertEquals(run.read().getAsJsonArray("tests").size(), 2);
        Assert.assertEquals(run.read().getAsJsonArray("suiteEndSteps").size(), 1);
    }

    @Test
    public void healId_isNeverUsedTwice() {
        Assert.assertNotEquals(RunReport.nextHealId(), RunReport.nextHealId());
        Assert.assertTrue(RunReport.nextHealId().startsWith(RunReport.runId() + "-h"));
    }
}

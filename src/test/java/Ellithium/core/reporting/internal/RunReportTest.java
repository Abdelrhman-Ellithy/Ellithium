package Ellithium.core.reporting.internal;

import org.mockito.Mockito;
import org.openqa.selenium.WebDriver;
import org.testng.Assert;
import org.testng.ITestClass;
import org.testng.ITestResult;
import org.testng.annotations.Test;

import java.util.HashSet;
import java.util.Set;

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

    @Test
    public void healId_isNeverUsedTwice() {
        Assert.assertNotEquals(RunReport.nextHealId(), RunReport.nextHealId());
        Assert.assertTrue(RunReport.nextHealId().startsWith(RunReport.runId() + "-h"));
    }
}

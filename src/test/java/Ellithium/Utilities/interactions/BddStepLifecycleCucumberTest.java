package Ellithium.Utilities.interactions;

import Ellithium.Utilities.interactions.cucumberfixture.BddContextSteps;
import Ellithium.core.ai.reporting.BddStepContext;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A real Cucumber run (feature file, glue, Ellithium's Cucumber listener): the healer's step context is the running step during the
 * step and is cleared when the scenario finishes, so the next scenario on the same thread never starts with the previous step.
 */
public class BddStepLifecycleCucumberTest {

    @Test
    public void stepContextFollowsTheRunningStepAndClearsBetweenScenarios() throws Exception {
        Path dir = Files.createTempDirectory("ellithium-bdd");
        Path feature = dir.resolve("checkout.feature");
        Files.writeString(feature, String.join("\n",
                "Feature: Checkout",
                "  Scenario: Pay",
                "    When the user clicks \"Pay now\" on the checkout page",
                "  Scenario: Cancel",
                "    When the user clicks \"Cancel order\" on the checkout page", ""), StandardCharsets.UTF_8);
        BddContextSteps.SEEN.clear();
        BddStepContext.clear();
        // runs for real (no skip): the listener's Allure plugin matches the Cucumber messages API (allure-cucumber8-jvm)
        byte status = io.cucumber.core.cli.Main.run(new String[]{feature.toString(),
                "--glue", "Ellithium.Utilities.interactions.cucumberfixture",
                "--plugin", "Ellithium.core.execution.listener.CucumberListener", "--monochrome"},
                Thread.currentThread().getContextClassLoader());
        Assert.assertEquals(status, (byte) 0, "the feature ran green");
        List<String> seen = BddContextSteps.SEEN;
        Assert.assertEquals(seen.size(), 4, seen.toString());
        Assert.assertEquals(seen.get(0), "before:null", "nothing before the first scenario");
        Assert.assertTrue(seen.get(1).startsWith("step:When the user clicks \"Pay now\" on the checkout page|thread:"), seen.get(1));
        Assert.assertEquals(seen.get(2), "before:null", "the previous scenario's step was cleared");
        Assert.assertTrue(seen.get(3).startsWith("step:When the user clicks \"Cancel order\" on the checkout page|thread:"), seen.get(3));
        Assert.assertEquals(seen.get(1).substring(seen.get(1).indexOf("|thread:")), seen.get(3).substring(seen.get(3).indexOf("|thread:")),
                "both scenarios ran on the same worker thread");
        Assert.assertNull(BddStepContext.current(), "nothing left on the thread after the run");
    }
}

package Ellithium.Utilities.interactions.cucumberfixture;

import Ellithium.core.ai.reporting.BddStepContext;
import io.cucumber.java.Before;
import io.cucumber.java.en.When;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Glue for the BDD step lifecycle test: records what the healer would read as the current step. */
public class BddContextSteps {
    /** "before:<step at scenario start>" and "step:<step during the step>" entries, in execution order. */
    public static final List<String> SEEN = new CopyOnWriteArrayList<>();

    @Before
    public void scenarioStarts() {
        SEEN.add("before:" + BddStepContext.current());
    }

    @When("the user clicks {string} on the checkout page")
    public void userClicks(String label) {
        SEEN.add("step:" + BddStepContext.current() + "|thread:" + Thread.currentThread().getId());
    }
}

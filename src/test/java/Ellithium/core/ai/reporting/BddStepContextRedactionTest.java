package Ellithium.core.ai.reporting;

import org.testng.Assert;
import org.testng.annotations.Test;

/** The step text written to heal reports never carries quoted values, e-mail addresses or numbers. */
public class BddStepContextRedactionTest {

    @Test
    public void reportedStepKeepsItsShapeButNotItsData() {
        Assert.assertEquals(BddStepContext.redacted("When user pays as \"Jane Doe\" with 4111 1111 1111 1111 from jane.doe@example.org"),
                "When user pays as \"…\" with <number> from <email>");
        Assert.assertEquals(BddStepContext.redacted("When the user enters 'secret-pass' into the user's password field"),
                "When the user enters \"…\" into the user's password field", "an apostrophe is not a quote");
        Assert.assertEquals(BddStepContext.redacted("Given the <role> opens order 42"), "Given the <role> opens order <number>",
                "outline placeholders are names, not data");
        Assert.assertEquals(BddStepContext.redacted("When the user saves the order"), "When the user saves the order");
        Assert.assertNull(BddStepContext.redacted(null));
    }

    @Test
    public void longInputIsRedactedInLinearTime() {
        String step = "When " + "x".repeat(200_000) + " and \"" + "y".repeat(100_000);
        long t0 = System.nanoTime();
        Assert.assertNotNull(BddStepContext.redacted(step));
        Assert.assertTrue((System.nanoTime() - t0) / 1e9 < 1.0, "no quadratic backtracking");
    }
}

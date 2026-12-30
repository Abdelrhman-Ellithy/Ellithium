package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.ai.dom.ExecutionTraceBuffer;
import Ellithium.core.ai.models.RecordedInteraction;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;

/**
 * Unit tests for the 10-step scrubbed execution trace ring buffer and its
 * prompt/teardown controls.
 */
public class ExecutionTraceBufferTest {

    @BeforeMethod
    public void resetBefore() {
        ExecutionTraceBuffer.clear();
        AIConfigLoader.setTier3ExecutionTraceIncluded(true);
    }

    @AfterMethod
    public void resetAfter() {
        ExecutionTraceBuffer.clear();
        AIConfigLoader.setTier3ExecutionTraceIncluded(true);
    }

    @Test
    public void ringBufferRetainsOnlyMostRecentTenSteps() {
        for (int i = 1; i <= 13; i++) {
            ExecutionTraceBuffer.record("click", "By.id: item-" + i, null, "clickItem" + i, "button");
        }
        List<RecordedInteraction> snap = ExecutionTraceBuffer.snapshot();
        Assert.assertEquals(snap.size(), 10, "Ring buffer must evict oldest entries at capacity 10");
        Assert.assertEquals(snap.get(0).getLocator(), "By.id: item-4");
        Assert.assertEquals(snap.get(9).getLocator(), "By.id: item-13");
    }

    @Test
    public void sensitiveFieldsMaskSecretsBeforeStoring() {
        String rawSecret = "S3cr3tP@ssw0rd!99";
        ExecutionTraceBuffer.record("sendKeys", "By.id: user-password", rawSecret, "enterPassword", "input");
        ExecutionTraceBuffer.record("sendKeys", "By.cssSelector: input[name='api_token']", "tok-live-987654321", "setToken", "input");
        ExecutionTraceBuffer.record("navigate", "https://app.example.com/auth?token=supersecretvalue&tab=profile", null, "openProfile", "");
        ExecutionTraceBuffer.record("sendKeys", "By.id: search-box", "wireless keyboard 4532019988776655 alice@corp.io", "searchCatalog", "input");
        ExecutionTraceBuffer.record("sendKeys", "By.xpath: //input[2]", "4821", "enterCode", "input");

        List<RecordedInteraction> snap = ExecutionTraceBuffer.snapshot();
        Assert.assertEquals(snap.size(), 5);
        Assert.assertEquals(snap.get(0).getData(), "[REDACTED_SECRET]");
        Assert.assertEquals(snap.get(1).getData(), "[REDACTED_SECRET]");
        Assert.assertFalse(snap.get(2).getLocator().contains("supersecretvalue"),
                "Sensitive query param token must be scrubbed in trace URL");
        Assert.assertTrue(snap.get(3).getData().startsWith("[REDACTED_INPUT"),
                "Non-sensitive sendKeys input must default to redacted form: " + snap.get(3).getData());
        Assert.assertTrue(snap.get(4).getData().startsWith("[REDACTED_INPUT"),
                "Generic-locator PIN/OTP sendKeys input must never store raw digits: " + snap.get(4).getData());

        String formatted = ExecutionTraceBuffer.formatForPrompt();
        Assert.assertFalse(formatted.contains(rawSecret), "Raw password must never appear in trace prompt");
        Assert.assertFalse(formatted.contains("tok-live-987654321"), "Raw API token must never appear in trace prompt");
        Assert.assertFalse(formatted.contains("alice@corp.io"), "Email PII must be scrubbed");
        Assert.assertFalse(formatted.contains("4821"), "Short PIN/OTP entered into generic locator must be redacted");
        Assert.assertTrue(formatted.contains("SEARCH-BOX") || formatted.contains("search-box"));
    }

    @Test
    public void stackWalkerOverloadRecordsWithoutFullStackTraceArray() {
        ExecutionTraceBuffer.recordFromListener("click", "By.id: checkout-btn", null);
        Assert.assertEquals(ExecutionTraceBuffer.size(), 1);
        Assert.assertTrue(ExecutionTraceBuffer.formatForPrompt().contains("CLICK target=By.id: checkout-btn"));
    }

    @Test
    public void clearRemovesCurrentThreadStateCompletely() {
        ExecutionTraceBuffer.record("click", "By.id: submit-btn", null, "submit", "button");
        Assert.assertEquals(ExecutionTraceBuffer.size(), 1);
        ExecutionTraceBuffer.clear();
        Assert.assertEquals(ExecutionTraceBuffer.size(), 0);
        Assert.assertEquals(ExecutionTraceBuffer.formatForPrompt(), "");
    }

    @Test
    public void recordFromListenerStoresWithZeroDriverCallsAndRespectsPromptFlag() {
        ExecutionTraceBuffer.recordFromListener(
                "click", "By.cssSelector: nav a.orders", null, Thread.currentThread().getStackTrace());
        Assert.assertEquals(ExecutionTraceBuffer.size(), 1);
        Assert.assertTrue(ExecutionTraceBuffer.formatForPrompt().contains("CLICK target=By.cssSelector: nav a.orders"));

        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id: broken-btn";
        ctx.executionTrace = ExecutionTraceBuffer.formatForPrompt();
        String promptWithTrace = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(promptWithTrace.contains("RECENT EXECUTION TRACE"),
                "Prompt must include execution trace when enabled");

        ctx.executionTrace = "";
        String promptWithoutTrace = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertFalse(promptWithoutTrace.contains("RECENT EXECUTION TRACE"),
                "Prompt must omit execution trace section when disabled/empty");
    }
}

package Ellithium.Utilities.interactions;

import Ellithium.core.ai.context.HealingContext;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.reporting.BddStepContext;
import Ellithium.core.ai.spi.ElementHealingPort;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/** The action layer's call-site intent reaches the healer through the healing context, and never leaks past its action. */
public class CallSiteIntentTest {

    /** Records the context bound while the healer runs. */
    private static final class CapturingPort implements ElementHealingPort {
        final AtomicReference<HealingContext> seen = new AtomicReference<>();
        @Override public HealOutcome heal(HealingRequest request) {
            seen.set(HealingContext.isBound() ? HealingContext.current() : null);
            return null;
        }
        @Override public By getCachedLocator(WebDriver driver, By brokenLocator) { return null; }
    }

    private static HealingRequest request(String action, String caller, String field) {
        return new HealingRequest(null, By.id("x"), new StackTraceElement[0], action, caller, field, "x", null);
    }

    @AfterMethod(alwaysRun = true)
    public void clearStep() { BddStepContext.clear(); }

    @Test
    public void payloadKindIsCoarseAndNeverTheValue() {
        Assert.assertEquals(CallSiteIntent.payloadKind("jane.doe@example.org"), "email");
        Assert.assertEquals(CallSiteIntent.payloadKind("https://example.org/a"), "url");
        Assert.assertEquals(CallSiteIntent.payloadKind("2026-12-10"), "date");
        Assert.assertEquals(CallSiteIntent.payloadKind("10/12/2026"), "date");
        Assert.assertEquals(CallSiteIntent.payloadKind("42"), "number");
        Assert.assertEquals(CallSiteIntent.payloadKind("+20 100 123 4567"), "phone");
        Assert.assertEquals(CallSiteIntent.payloadKind("Jane Doe"), "text");
        Assert.assertNull(CallSiteIntent.payloadKind("  "));
    }

    @Test
    public void entriesReachTheHealerWithTheCarrierMark() {
        CapturingPort port = new CapturingPort();
        Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, "Canada"));
        try {
            CallSiteIntent.heal(port, request("selectDropdownByText", "chooseCountry", "countrySelect"));
        } finally {
            CallSiteIntent.restore(outer);
        }
        HealingContext ctx = port.seen.get();
        Assert.assertNotNull(ctx);
        Map<String, Object> m = ctx.metadata();
        Assert.assertEquals(m.get(CallSiteIntent.OPTION_TEXT), "Canada");
        Assert.assertEquals(m.get(CallSiteIntent.FIELD), "countrySelect");
        Assert.assertEquals(m.get(CallSiteIntent.CALLER), "chooseCountry");
        Assert.assertEquals(m.get(CallSiteIntent.CARRIER), Boolean.TRUE);
    }

    @Test
    public void bddStepAndAttributeAreCarried() {
        CapturingPort port = new CapturingPort();
        BddStepContext.set("When the user opens the Documentation link");
        Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.ATTRIBUTE, "href"));
        try {
            CallSiteIntent.heal(port, request("getAttributeValue", "unknown", null));
        } finally {
            CallSiteIntent.restore(outer);
        }
        Map<String, Object> m = port.seen.get().metadata();
        Assert.assertEquals(m.get(CallSiteIntent.ATTRIBUTE), "href");
        Assert.assertEquals(m.get(CallSiteIntent.BDD_STEP), "When the user opens the Documentation link");
        Assert.assertFalse(m.containsKey(CallSiteIntent.CALLER), "'unknown' is not a caller");
    }

    @Test
    public void intentDoesNotLeakIntoTheNextAction() {
        CapturingPort port = new CapturingPort();
        CallSiteIntent.restore(CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.PAYLOAD_KIND, "email")));
        CallSiteIntent.heal(port, request("clickOnElement", null, null));
        Assert.assertNull(port.seen.get(), "nothing to carry: the port runs without a context");
    }

    @Test
    public void nestedActionsRestoreTheOuterIntent() {
        CapturingPort port = new CapturingPort();
        Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, "Outer"));
        try {
            CallSiteIntent.restore(CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, "Inner")));
            CallSiteIntent.heal(port, request("selectDropdownByText", null, null));
        } finally {
            CallSiteIntent.restore(outer);
        }
        Assert.assertEquals(port.seen.get().metadata().get(CallSiteIntent.OPTION_TEXT), "Outer");
    }
    @Test
    public void intentIsIsolatedBetweenParallelThreads() throws Exception {
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ConcurrentLinkedQueue<String> errors = new java.util.concurrent.ConcurrentLinkedQueue<>();
        Runnable worker = () -> {
            String mine = Thread.currentThread().getName();
            CapturingPort port = new CapturingPort();
            try {
                for (int k = 0; k < 300; k++) {
                    Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, mine));
                    try {
                        barrier.await();
                        CallSiteIntent.heal(port, request("selectDropdownByText", null, null));
                    } finally {
                        CallSiteIntent.restore(outer);
                    }
                    Object seen = port.seen.get().metadata().get(CallSiteIntent.OPTION_TEXT);
                    if (!mine.equals(seen)) errors.add(mine + " saw " + seen);
                    port.seen.set(null);
                    CallSiteIntent.heal(port, request("clickOnElement", null, null));
                    if (port.seen.get() != null) errors.add(mine + " kept intent after restore");
                }
            } catch (Exception e) {
                errors.add(mine + ": " + e);
            }
        };
        Thread a = new Thread(worker, "Alpha"), b = new Thread(worker, "Beta");
        a.start(); b.start(); a.join(30_000); b.join(30_000);
        Assert.assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    public void payloadKindBoundaries() {
        Assert.assertEquals(CallSiteIntent.payloadKind("+20 12-34"), "text", "6 digits is not a phone number");
        Assert.assertEquals(CallSiteIntent.payloadKind("+20 123 4567"), "phone", "7 or more digits");
        Assert.assertEquals(CallSiteIntent.payloadKind("+20 100 123 4567 8901 23"), "text", "longer than a phone number");
        Assert.assertEquals(CallSiteIntent.payloadKind("  42  "), "number", "trimmed before classification");
        Assert.assertNull(CallSiteIntent.payloadKind("   "));
        Assert.assertEquals(CallSiteIntent.payloadKind("user@host"), "text", "no domain suffix is not an e-mail");
        Assert.assertEquals(CallSiteIntent.payloadKind("2026-13-45"), "date", "shape only: the classifier never parses dates");
        java.util.Random rnd = new java.util.Random(7);
        for (int k = 0; k < 5_000; k++) {
            StringBuilder sb = new StringBuilder();
            for (int n = rnd.nextInt(40); n > 0; n--) sb.append((char) (32 + rnd.nextInt(95)));
            String kind = CallSiteIntent.payloadKind(sb);
            Assert.assertTrue(kind == null || java.util.Set.of("email", "url", "date", "number", "phone", "text").contains(kind), kind);
        }
    }

    @Test
    public void recordingIntentAddsNoFrameBetweenTheActionAndItsCaller() {
        java.util.List<StackTraceElement[]> stacks = new java.util.ArrayList<>();
        org.openqa.selenium.WebDriver driver = org.mockito.Mockito.mock(org.openqa.selenium.WebDriver.class, inv -> {
            if (inv.getMethod().getName().startsWith("findElement")) {
                stacks.add(Thread.currentThread().getStackTrace());
                throw new org.openqa.selenium.NoSuchSessionException("stop before any heal");
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(inv);
        });
        ElementActions<org.openqa.selenium.WebDriver> elements = new ElementActions<>(driver);
        SelectActions<org.openqa.selenium.WebDriver> select = new SelectActions<>(driver);
        Runnable[] actions = {
                () -> elements.sendData(By.id("email"), "jane@example.org", 1, 50),
                () -> elements.getAttributeValue(By.id("email"), "href", 1, 50),
                () -> select.selectDropdownByText(By.id("country"), "Canada", 1, 50),
                () -> select.selectDropdownByValue(By.id("country"), "CA", 1, 50)};
        String[] names = {"sendData", "getAttributeValue", "selectDropdownByText", "selectDropdownByValue"};
        for (int k = 0; k < actions.length; k++) {
            stacks.clear();
            try { actions[k].run(); } catch (RuntimeException expected) { }
            Assert.assertFalse(stacks.isEmpty(), names[k] + " reached the driver");
            StackTraceElement[] st = stacks.get(0);
            int action = -1;
            for (int f = 0; f < st.length; f++) {
                Assert.assertFalse(st[f].getMethodName().startsWith("lambda$" + names[k]), "intent recording added a lambda frame: " + st[f]);
                if (st[f].getMethodName().equals(names[k]) && st[f].getClassName().endsWith("Actions")) action = f;
            }
            Assert.assertTrue(action >= 0, names[k] + " frame missing");
            Assert.assertEquals(st[action + 1].getClassName(), CallSiteIntentTest.class.getName() + "", "caller frame directly above " + names[k]);
        }
        CapturingPort port = new CapturingPort();
        CallSiteIntent.heal(port, request("clickOnElement", null, null));
        Assert.assertNull(port.seen.get(), "every action restored its intent, even when it failed");
    }
    @Test
    public void aHealAlreadyInProgressKeepsItsOwnContext() {
        CapturingPort port = new CapturingPort();
        HealingContext inProgress = HealingContext.of(request("clickOnElement", "outerCaller", null), 15_000L);
        Map<String, Object> outer = CallSiteIntent.push(CallSiteIntent.entry(CallSiteIntent.OPTION_TEXT, "Canada"));
        try {
            HealingContext.getWith(inProgress, () -> CallSiteIntent.heal(port, request("selectDropdownByText", "innerCaller", "country")));
        } finally {
            CallSiteIntent.restore(outer);
        }
        Assert.assertSame(port.seen.get(), inProgress, "a nested lookup runs inside the heal in progress, not in a new carrier");
    }

    @Test
    public void aCarrierIsReplacedByTheInnerActionsIntent() {
        CapturingPort port = new CapturingPort();
        HealingContext carrier = HealingContext.of(null, null, By.id("x"), "clickOnElement", 0L,
                Map.of(CallSiteIntent.CARRIER, Boolean.TRUE, CallSiteIntent.CALLER, "outerCaller"));
        HealingContext.getWith(carrier, () -> CallSiteIntent.heal(port, request("sendData", "innerCaller", "email")));
        Assert.assertNotSame(port.seen.get(), carrier);
        Assert.assertEquals(port.seen.get().metadata().get(CallSiteIntent.CALLER), "innerCaller");
    }
}

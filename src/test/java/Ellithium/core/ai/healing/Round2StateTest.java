package Ellithium.core.ai.healing;

import Ellithium.core.ai.HealingTelemetryStore;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.HealingTelemetryStore.TelemetryRecord;
import com.google.gson.Gson;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.annotations.Test;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.testng.Assert.*;

/** Round 2: shared per-baseline state under parallel heals, telemetry attribution contract, real (proxy) drivers validated. */
public class Round2StateTest {

    private static ElementFingerprint baselineWithStruct(String parentTag) {
        return new Gson().fromJson("{\"struct\":{\"ptag\":\"" + parentTag + "\",\"cidx\":2}}", ElementFingerprint.class);
    }

    @Test
    public void structuralSignatureIsParsedOncePerBaselineAndNeverMixedAcrossThreads() throws Exception {
        ElementFingerprint a = baselineWithStruct("form"), b = baselineWithStruct("nav");
        Map<String, Object> first = StructuralTerms.baselineStruct(a);
        assertEquals(first.get("ptag"), "form");
        assertSame(StructuralTerms.baselineStruct(a), first, "one parse per baseline object");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int tt = t;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 2_000; i++) {
                    ElementFingerprint x = ((i + tt) & 1) == 0 ? a : b;
                    Object tag = StructuralTerms.baselineStruct(x).get("ptag");
                    if (!(x == a ? "form" : "nav").equals(tag)) return false;
                }
                return true;
            }));
        }
        for (Future<Boolean> f : fs) assertTrue(f.get(60, TimeUnit.SECONDS), "a thread saw another baseline's signature");
        pool.shutdownNow();
        assertNull(StructuralTerms.baselineStruct(new ElementFingerprint()), "no signature stays no signature");
        assertNull(StructuralTerms.baselineStruct(null));
    }

    @Test
    public void clearedTestOptsOutOfAttributionWhileUnsetFallsBack() {
        HealingTelemetryStore.clear();
        HealingTelemetryStore.setCurrentTest("suite.A");
        HealingTelemetryStore.record(1, "By.id: r2-a", "By.id: b", 0.9, true);
        HealingTelemetryStore.clearCurrentTest();
        HealingTelemetryStore.record(1, "By.id: r2-b", "By.id: b", 0.9, true);
        List<TelemetryRecord> all = HealingTelemetryStore.getAllRecords();
        assertEquals(all.get(all.size() - 2).testId, "suite.A");
        assertNull(all.get(all.size() - 1).testId, "after an explicit clear a heal is attributed to no test");
        assertNull(HealingTelemetryStore.getCurrentTest());
    }

    @Test
    public void dynamicProxyDriverIsTreatedAsARealDriver() {
        AtomicInteger lookups = new AtomicInteger();
        WebElement target = mock(WebElement.class), other = mock(WebElement.class);
        WebDriver proxy = (WebDriver) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{WebDriver.class, JavascriptExecutor.class}, (p, m, args) -> switch (m.getName()) {
                    case "findElements" -> {
                        lookups.incrementAndGet();
                        yield args[0].toString().contains("#pay-2") ? List.of(target) : List.of(target, other);
                    }
                    case "executeScript" -> "#pay-2";   // the element's unique structural path
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    case "toString" -> "proxy-driver";
                    default -> null;
                });
        By candidate = By.cssSelector("button.pay");
        By out = BaselineStore.ensureUniqueWebLocator(proxy, target, candidate);
        assertEquals(lookups.get(), 2, "the candidate and the structural path were both checked (a proxy used to skip both as a 'mock')");
        assertEquals(out, By.cssSelector("#pay-2"), "a candidate matching two elements is replaced by the unique structural path");
    }

    @Test
    public void softAssertScopeLeavesNoEntryAfterTheOutermostScope() {
        assertFalse(Ellithium.Utilities.assertion.fluent.SoftAssertScope.isSoft());
        try (var outer = Ellithium.Utilities.assertion.fluent.SoftAssertScope.open()) {
            try (var inner = Ellithium.Utilities.assertion.fluent.SoftAssertScope.open()) {
                assertTrue(Ellithium.Utilities.assertion.fluent.SoftAssertScope.isSoft());
            }
            assertTrue(Ellithium.Utilities.assertion.fluent.SoftAssertScope.isSoft(), "outer scope restored");
        }
        assertFalse(Ellithium.Utilities.assertion.fluent.SoftAssertScope.isSoft());
    }
}

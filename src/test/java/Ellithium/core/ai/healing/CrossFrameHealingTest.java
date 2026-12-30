package Ellithium.core.ai.healing;

import Ellithium.core.ai.context.HealingContext;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.reporting.AIHealingReporter;
import Ellithium.core.ai.spi.HealingTier;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.openqa.selenium.*;
import org.testng.annotations.Test;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

/**
 * Cross-frame healing in the orchestrator: after the caller's own document gives no heal, the local tiers run in the page's other
 * same-origin documents (descendants first, then by tree distance, at most MAX_FRAMES_SEARCHED, MAX_FRAME_DEPTH levels below the caller);
 * the driver stays where a heal is found and the caller's exact frame path is handed to the action layer; without a heal the driver is
 * back in the caller's frame; frameless pages cost nothing; session loss ends the heal; a detached frame is skipped.
 */
public class CrossFrameHealingTest {

    // ───────────── pure helpers ─────────────

    @Test
    public void framePositionParsesPathAndTopFrameCount() {
        HealingOrchestrator.FramePosition p = HealingOrchestrator.parseFramePosition(List.of(0L, 2L, 3L));
        assertEquals(p.path(), List.of(0L, 2L));
        assertEquals(p.topFrames(), 3);
        HealingOrchestrator.FramePosition top = HealingOrchestrator.parseFramePosition(List.of(0L));
        assertEquals(top.path(), List.of());
        assertEquals(top.topFrames(), 0, "a top document without frames");
        assertEquals(HealingOrchestrator.parseFramePosition(List.of(-1L)).topFrames(), Integer.MAX_VALUE, "unknown count = may have frames");
        assertNull(HealingOrchestrator.parseFramePosition(null));
        assertNull(HealingOrchestrator.parseFramePosition(List.of()));
        assertNull(HealingOrchestrator.parseFramePosition(List.of(0L, "x", 1L)));
    }

    @Test
    public void frameTreeParsingDropsMalformedPaths() {
        List<Object> raw = List.of(List.of(0L), List.of(1L, 0L), List.of(), List.of(-1L), List.of("a"), "junk", List.of(2L));
        assertEquals(HealingOrchestrator.parseFrameTree(raw), List.of(List.of(0L), List.of(1L, 0L), List.of(2L)));
        assertEquals(HealingOrchestrator.parseFrameTree(null), List.of());
    }

    @Test
    public void topCallerSearchesFramesNearestFirstWithinDepth() {
        List<List<Long>> frames = List.of(List.of(0L), List.of(0L, 0L), List.of(0L, 0L, 0L), List.of(1L));
        assertEquals(HealingOrchestrator.searchOrder(List.of(), frames), List.of(List.of(0L), List.of(1L), List.of(0L, 0L)),
                "depth > " + HealingOrchestrator.MAX_FRAME_DEPTH + " below the caller is never searched");
    }

    @Test
    public void framedCallerSearchesDescendantsThenTopThenSiblings() {
        List<List<Long>> frames = List.of(List.of(0L), List.of(0L, 0L), List.of(1L), List.of(1L, 0L));
        assertEquals(HealingOrchestrator.searchOrder(List.of(1L), frames),
                List.of(List.of(1L, 0L), List.of(), List.of(0L), List.of(0L, 0L)),
                "own descendants, then the top document (distance 1), the sibling (2) and its child (3); never the caller itself");
    }

    @Test
    public void searchIsCapped() {
        List<List<Long>> frames = new ArrayList<>();
        for (long i = 0; i < 20; i++) frames.add(List.of(i));
        List<List<Long>> order = HealingOrchestrator.searchOrder(List.of(), frames);
        assertEquals(order.size(), HealingOrchestrator.MAX_FRAMES_SEARCHED);
        assertEquals(order.get(0), List.of(0L), "document order breaks distance ties");
    }

    // ───────────── orchestrator behaviour on a fake framed page ─────────────

    @Test
    public void topCallerHealInChildFrameStaysThereAndReportsTheCallerPath() {
        FramePage page = new FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        HealingTier tier = tierHealingIn(page, List.of(1L));
        AtomicReference<List<Long>> back = new AtomicReference<>();
        HealOutcome outcome = healWithCarrier(page, tier, back);
        assertNotNull(outcome);
        assertNotNull(outcome.element());
        assertEquals(page.path, List.of(1L), "the driver stays in the frame where the healed element lives");
        assertEquals(back.get(), List.of(), "the action layer is told the caller's own frame path (top)");
        assertEquals(page.tierCalls, List.of(List.of(), List.of(0L), List.of(1L)), "caller first, then frames in document order");
    }

    @Test
    public void framedCallerHealInSiblingFrameReportsTheExactCallerPath() {
        FramePage page = new FramePage(List.of(1L), List.of(List.of(0L), List.of(1L), List.of(1L, 0L)));
        HealingTier tier = tierHealingIn(page, List.of(0L));
        AtomicReference<List<Long>> back = new AtomicReference<>();
        HealOutcome outcome = healWithCarrier(page, tier, back);
        assertNotNull(outcome);
        assertEquals(page.path, List.of(0L));
        assertEquals(back.get(), List.of(1L));
        assertEquals(page.tierCalls, List.of(List.of(1L), List.of(1L, 0L), List.of(), List.of(0L)));
    }

    @Test
    public void noHealAnywhereReturnsTheDriverToTheCallerFrame() {
        FramePage page = new FramePage(List.of(1L), List.of(List.of(0L), List.of(1L), List.of(1L, 0L)));
        HealingTier tier = tierHealingIn(page, null);
        AtomicReference<List<Long>> back = new AtomicReference<>();
        assertNull(healWithCarrier(page, tier, back));
        assertEquals(page.path, List.of(1L), "abstention leaves the caller exactly where it was");
        assertNull(back.get(), "nothing to return to: no heal in another frame");
    }

    @Test
    public void framelessPageCostsNoFrameWork() {
        FramePage page = new FramePage(List.of(), List.of());
        HealingTier tier = tierHealingIn(page, null);
        assertNull(healWithCarrier(page, tier, new AtomicReference<>()));
        assertEquals(page.tierCalls, List.of(List.of()), "one evaluation in the caller's document only");
        assertEquals(page.treeScriptCalls, 0, "the frame tree is never read on a page without frames");
        assertEquals(page.switches, 0, "no frame switch at all");
    }

    @Test
    public void detachedFrameIsSkipped() {
        FramePage page = new FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        page.failingFrame = 0;
        page.failure = () -> new NoSuchFrameException("detached");
        HealingTier tier = tierHealingIn(page, List.of(1L));
        HealOutcome outcome = healWithCarrier(page, tier, new AtomicReference<>());
        assertNotNull(outcome);
        assertEquals(page.path, List.of(1L));
    }

    @Test
    public void lostSessionEndsTheHeal() {
        FramePage page = new FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        page.failingFrame = 0;
        page.failure = () -> new NoSuchSessionException("gone");
        HealingTier tier = tierHealingIn(page, List.of(1L));
        expectThrows(NoSuchSessionException.class, () -> healWithCarrier(page, tier, new AtomicReference<>()));
    }

    @Test
    public void baselineInsideAFrameIsNotSearchedTwice() {
        FramePage page = new FramePage(List.of(), List.of(List.of(0L)));
        HealingTier tier = tierHealingIn(page, List.of(0L));
        Ellithium.core.ai.models.ElementFingerprint framed = mock(Ellithium.core.ai.models.ElementFingerprint.class);
        when(framed.isInsideIframe()).thenReturn(true);
        when(framed.enterIframeContext(any())).thenReturn(false);
        HealingRequest request = new HealingRequest(page.driver, By.id("pay-button"), new StackTraceElement[0],
                "clickOnElement", "pay", "payButton", "button", framed);
        assertNull(runHeal(tier, request));
        assertEquals(page.treeScriptCalls, 0, "the tiers enter a baseline's own frame themselves");
    }

    @Test
    public void warmBaselineInTheTopDocumentNeverSearchesOtherFrames() {
        FramePage page = new FramePage(List.of(), List.of(List.of(0L), List.of(1L)));
        HealingTier tier = tierHealingIn(page, List.of(1L));
        Ellithium.core.ai.models.ElementFingerprint top = mock(Ellithium.core.ai.models.ElementFingerprint.class);
        when(top.isInsideIframe()).thenReturn(false);
        HealingRequest request = new HealingRequest(page.driver, By.id("pay-button"), new StackTraceElement[0],
                "clickOnElement", "pay", "payButton", "button", top);
        assertNull(runHeal(tier, request), "a warm abstention stays an abstention: no extra documents to over-heal into");
        assertEquals(page.treeScriptCalls, 0);
        assertEquals(page.tierCalls, List.of(List.of()));
    }

    @Test
    public void healContextDropsTheCarrierMarkButKeepsTheIntent() {
        AtomicReference<List<Long>> back = new AtomicReference<>();
        Map<String, Object> meta = new HashMap<>();
        meta.put(ColdIntent.CARRIER_KEY, Boolean.TRUE);
        meta.put(ColdIntent.FRAME_RETURN_KEY, back);
        meta.put("intent.field", "payButton");
        HealingContext carrier = HealingContext.of(null, null, By.id("x"), "clickOnElement", 0L, meta);
        HealingRequest request = new HealingRequest(mock(WebDriver.class), By.id("x"), new StackTraceElement[0],
                "clickOnElement", "pay", "payButton", "button", null);
        HealingContext fresh = HealingOrchestrator.freshContext(carrier, request, 15_000L);
        assertNotNull(fresh);
        assertFalse(fresh.metadata().containsKey(ColdIntent.CARRIER_KEY), "inside a heal, a nested lookup must not start a second heal");
        assertSame(fresh.metadata().get(ColdIntent.FRAME_RETURN_KEY), back);
        assertEquals(fresh.metadata().get("intent.field"), "payButton");
        assertNull(HealingOrchestrator.freshContext(fresh, request, 15_000L), "a heal in progress is never replaced");
    }

    // ───────────── fixtures ─────────────

    private static HealOutcome healWithCarrier(FramePage page, HealingTier tier, AtomicReference<List<Long>> back) {
        HealingRequest request = new HealingRequest(page.driver, By.id("pay-button"), new StackTraceElement[0],
                "clickOnElement", "pay", "payButton", "button", null);
        Map<String, Object> meta = new HashMap<>();
        meta.put(ColdIntent.CARRIER_KEY, Boolean.TRUE);
        meta.put(ColdIntent.FRAME_RETURN_KEY, back);
        HealingContext carrier = HealingContext.of(null, null, request.brokenLocator(), request.actionType(), 0L, meta);
        return HealingContext.getWith(carrier, () -> runHeal(tier, request));
    }

    private static HealOutcome runHeal(HealingTier tier, HealingRequest request) {
        try (MockedStatic<AIHealingReporter> reporter = Mockito.mockStatic(AIHealingReporter.class);
             MockedStatic<AISelfHealer> aiHealer = Mockito.mockStatic(AISelfHealer.class);
             MockedStatic<BaselineStore> bs = Mockito.mockStatic(BaselineStore.class);
             MockedStatic<HealedLocatorBuilder> hlb = Mockito.mockStatic(HealedLocatorBuilder.class)) {
            hlb.when(() -> HealedLocatorBuilder.build(any(), any(), any())).thenReturn(By.id("pay-now"));
            return new HealingOrchestrator(List.of(tier)).heal(request);
        }
    }

    /** A Tier-2 stand-in that heals only when the driver is in {@code where} (null = never), recording where it was asked. */
    private static HealingTier tierHealingIn(FramePage page, List<Long> where) {
        WebElement button = mock(WebElement.class);
        when(button.getTagName()).thenReturn("button");
        when(button.isEnabled()).thenReturn(true);
        HealingTier tier = mock(HealingTier.class);
        when(tier.order()).thenReturn(2);
        when(tier.isAvailable()).thenReturn(true);
        when(tier.persistsOwnHeal()).thenReturn(false);
        when(tier.heal(any())).thenAnswer(inv -> {
            page.tierCalls.add(List.copyOf(page.path));
            return where != null && where.equals(page.path) ? HealOutcome.of(button, By.id("pay-now"), 0.9, 2) : null;
        });
        return tier;
    }

    /** A page with a frame tree; the driver's current browsing context is {@link #path}. */
    static final class FramePage {
        final List<Long> path;
        final List<List<Long>> frames;
        final List<List<Long>> tierCalls = new ArrayList<>();
        int treeScriptCalls, switches;
        int failingFrame = -1;
        /** What findElements returns in the current frame path (empty by default). */
        java.util.function.Function<List<Long>, List<WebElement>> finder = p -> List.of();
        /** What the frame-identity script returns in the current frame path (null = unknown). */
        java.util.function.Function<List<Long>, Object> identity = p -> null;
        java.util.function.Supplier<WebDriverException> failure;
        final WebDriver driver;

        FramePage(List<Long> start, List<List<Long>> frames) {
            this.path = new ArrayList<>(start);
            this.frames = frames;
            WebDriver.TargetLocator target = mock(WebDriver.TargetLocator.class, inv -> switch (inv.getMethod().getName()) {
                case "defaultContent" -> { switches++; path.clear(); yield fakeDriver(); }
                case "frame" -> {
                    if (!(inv.getArgument(0) instanceof Integer i)) yield fakeDriver();
                    switches++;
                    if (i == failingFrame) throw failure.get();
                    path.add((long) i);
                    yield fakeDriver();
                }
                default -> null;
            });
            this.driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class).defaultAnswer(inv -> {
                switch (inv.getMethod().getName()) {
                    case "switchTo": return target;
                    case "findElements": return finder.apply(List.copyOf(path));
                    case "findElement": throw new org.openqa.selenium.NoSuchElementException("none");
                    case "executeScript": return script(inv.getArgument(0));
                    default: return RETURNS_DEFAULTS.answer(inv);
                }
            }));
        }

        private WebDriver fakeDriver() { return driver; }

        private Object script(String script) {
            if (script.contains("window.name")) return identity.apply(List.copyOf(path));
            if (script.contains("window.top.frames.length")) {
                List<Object> r = new ArrayList<>(path);
                r.add((long) frames.stream().filter(f -> f.size() == 1).count());
                return r;
            }
            if (script.contains("walk(window, [], 0)")) {
                treeScriptCalls++;
                return new ArrayList<Object>(frames);
            }
            return null;
        }
    }
}

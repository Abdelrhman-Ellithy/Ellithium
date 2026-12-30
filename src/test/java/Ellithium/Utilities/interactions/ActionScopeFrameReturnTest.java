package Ellithium.Utilities.interactions;

import Ellithium.core.ai.context.HealingContext;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;
import Ellithium.core.ai.spi.ElementHealingPort;
import org.mockito.InOrder;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

/**
 * The action scope (CallSiteIntent.enterAction / exitAction, BaseActions.inActionScope): a value or void interaction whose heal was found
 * in another frame runs there and returns the driver to the caller's exact frame path afterwards, also when it fails; element-returning
 * lookups outside an action keep the driver where the element lives; nested scopes return once; no thread-local state survives.
 */
public class ActionScopeFrameReturnTest {

    private WebDriver driver;
    private WebDriver.TargetLocator target;

    @org.testng.annotations.BeforeMethod
    public void freshDriver() {
        driver = mock(WebDriver.class, withSettings().extraInterfaces(JavascriptExecutor.class));
        target = mock(WebDriver.TargetLocator.class);
        when(driver.switchTo()).thenReturn(target);
        when(target.defaultContent()).thenReturn(driver);
        when(target.frame(anyInt())).thenReturn(driver);
    }

    @AfterMethod(alwaysRun = true)
    public void noResidue() {
        assertFalse(CallSiteIntent.hasActionState(), "no action-scope state may survive on the thread");
    }

    @Test
    public void healerFrameReturnKeyMatchesTheActionLayer() throws Exception {
        java.lang.reflect.Field f = Class.forName("Ellithium.core.ai.healing.ColdIntent").getDeclaredField("FRAME_RETURN_KEY");
        f.setAccessible(true);
        assertEquals(f.get(null), CallSiteIntent.FRAME_RETURN, "the healer and the action layer must use the same metadata key");
        java.lang.reflect.Field c = Class.forName("Ellithium.core.ai.healing.ColdIntent").getDeclaredField("CARRIER_KEY");
        c.setAccessible(true);
        assertEquals(c.get(null), CallSiteIntent.CARRIER);
    }

    @Test
    public void actionHealedInAnotherFrameReturnsToTheExactCallerPath() {
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(portReporting(List.of(0L, 2L)), request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        InOrder order = inOrder(target);
        order.verify(target).defaultContent();
        order.verify(target).frame(0);
        order.verify(target).frame(2);
        order.verifyNoMoreInteractions();
    }

    @Test
    public void topCallerIsReturnedToTheTopDocument() {
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(portReporting(List.of()), request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        verify(target).defaultContent();
        verify(target, never()).frame(anyInt());
    }

    @Test
    public void lookupOutsideAnActionStaysWhereTheElementLives() {
        CallSiteIntent.heal(portReporting(List.of(1L)), request());
        verifyNoInteractions(target);
    }

    @Test
    public void everyHealInsideAnActionCarriesAFrameReturnHolder() {
        java.util.concurrent.atomic.AtomicBoolean carried = new java.util.concurrent.atomic.AtomicBoolean();
        ElementHealingPort port = mock(ElementHealingPort.class);
        when(port.heal(any())).thenAnswer(inv -> {
            carried.set(HealingContext.isBound()
                    && HealingContext.current().metadata().get(CallSiteIntent.FRAME_RETURN) instanceof AtomicReference<?>);
            return null;
        });
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(port, request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        assertTrue(carried.get(), "a heal during an action must be able to hand back the caller's frame");
    }

    @Test
    public void healInTheCallersOwnDocumentNeedsNoSwitch() {
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(portReporting(null), request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        verifyNoInteractions(target);
    }

    @Test
    public void nestedScopesReturnOnceWhenTheOutermostEnds() {
        CallSiteIntent.enterAction();
        CallSiteIntent.enterAction();
        CallSiteIntent.heal(portReporting(List.of(3L)), request());
        CallSiteIntent.exitAction(driver);
        verifyNoInteractions(target);
        assertTrue(CallSiteIntent.hasActionState());
        CallSiteIntent.exitAction(driver);
        verify(target).defaultContent();
        verify(target).frame(3);
    }

    @Test
    public void firstHealOfTheActionDecidesTheReturnPath() {
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(portReporting(List.of(1L)), request());
            CallSiteIntent.heal(portReporting(List.of(2L)), request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        verify(target).frame(1);
        verify(target, never()).frame(2);
    }

    @Test
    public void exitWithoutEnterIsANoOp() {
        CallSiteIntent.exitAction(driver);
        verifyNoInteractions(target);
    }

    @Test
    public void failingInteractionStillReturnsTheCaller() {
        ElementActions<WebDriver> actions = new ElementActions<>(driver);
        expectThrows(IllegalStateException.class, () -> actions.inActionScope(() -> {
            CallSiteIntent.heal(portReporting(List.of(4L)), request());
            throw new IllegalStateException("click intercepted");
        }));
        verify(target).defaultContent();
        verify(target).frame(4);
    }

    @Test
    public void callerFrameThatVanishedFallsBackToTheTopDocument() {
        when(target.frame(7)).thenThrow(new org.openqa.selenium.NoSuchFrameException("navigated away"));
        CallSiteIntent.enterAction();
        try {
            CallSiteIntent.heal(portReporting(List.of(7L)), request());
        } finally {
            CallSiteIntent.exitAction(driver);
        }
        verify(target, times(2)).defaultContent();
    }

    // ───────────── fixtures ─────────────

    /** A healer stand-in that reports (through the heal's metadata) the caller path it found the heal outside of; null = healed in place. */
    @SuppressWarnings("unchecked")
    private static ElementHealingPort portReporting(List<Long> callerPath) {
        ElementHealingPort port = mock(ElementHealingPort.class);
        when(port.heal(any())).thenAnswer(inv -> {
            Object holder = HealingContext.isBound() ? HealingContext.current().metadata().get(CallSiteIntent.FRAME_RETURN) : null;
            if (holder != null && callerPath != null) ((AtomicReference<List<Long>>) holder).set(callerPath);
            return HealOutcome.of(mock(WebElement.class), By.id("healed"), 0.9, 2);
        });
        return port;
    }

    private HealingRequest request() {
        return new HealingRequest(driver, By.id("pay"), new StackTraceElement[0], "clickOnElement", "pay", "payButton", "button", null);
    }
}

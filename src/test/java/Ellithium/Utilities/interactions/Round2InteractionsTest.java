package Ellithium.Utilities.interactions;

import Ellithium.core.execution.listener.ListenerLogSuppression;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

/** Round 2: shadow-search CSS escaping and listener suppression hygiene. */
public class Round2InteractionsTest {

    @Test
    public void idsStartingWithADigitBecomeValidCss() {
        assertEquals(ShadowDomResolver.convertSimpleXpathToCss("//div[@id='1abc']"), "div#\\31 abc");
        assertEquals(ShadowDomResolver.convertSimpleXpathToCss("//div[@id='-2x']"), "div#-\\32 x");
        assertEquals(ShadowDomResolver.convertSimpleXpathToCss("//div[@id='main-1']"), "div#main-1", "ordinary ids unchanged");
    }

    @Test
    public void attributeValuesEscapeBackslashBeforeQuote() {
        assertEquals(ShadowDomResolver.convertSimpleXpathToCss("//input[@name='a\\b']"), "input[name='a\\\\b']");
    }

    @Test
    public void suppressionCounterIsBalancedAndReentrant() {
        assertFalse(ListenerLogSuppression.isSuppressed());
        ListenerLogSuppression.suppress();
        ListenerLogSuppression.suppress();
        ListenerLogSuppression.resume();
        assertTrue(ListenerLogSuppression.isSuppressed());
        ListenerLogSuppression.resume();
        assertFalse(ListenerLogSuppression.isSuppressed());
        ListenerLogSuppression.resume();   // an extra resume never goes negative
        assertFalse(ListenerLogSuppression.isSuppressed());
    }
}

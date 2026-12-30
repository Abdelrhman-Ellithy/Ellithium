package Ellithium.core.execution.listener;

import Ellithium.core.ai.security.PIIBoundary;
import io.restassured.http.Header;
import io.restassured.http.Headers;
import org.openqa.selenium.WebElement;
import org.testng.annotations.Test;

import java.util.Map;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

/**
 * Local execution reports mask secrets only (passwords, tokens, auth headers, cookie values, secret URL parameters) and show personal
 * test data as it is, consistently for getText, getAttribute and alert text; model-bound and persisted text keeps full PII scrubbing.
 */
public class SecretsOnlyReportTest {

    @Test
    public void personalTestDataIsShownSecretsAreNot() {
        String text = "Contact jane@shop.test or +1 415 555 0100, card 4111 1111 1111 1111. "
                + "Authorization: Bearer abc.def.ghi password=hunter2 eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.sig";
        String shown = PIIBoundary.redactSecrets(text);
        assertTrue(shown.contains("jane@shop.test"), shown);
        assertTrue(shown.contains("+1 415 555 0100"), shown);
        assertTrue(shown.contains("4111 1111 1111 1111"), shown);
        assertFalse(shown.contains("abc.def.ghi"), shown);
        assertFalse(shown.contains("hunter2"), shown);
        assertFalse(shown.contains("eyJzdWIiOiIxMjM0NTY3ODkwIn0"), shown);
        assertEquals(PIIBoundary.redactSecrets("Go to https://shop.test/reset?token=abc123&lang=en"),
                "Go to https://shop.test/reset?token=[REDACTED]&lang=en");
        assertEquals(PIIBoundary.redactSecrets("See #section-2 and #tab=reviews"), "See #section-2 and #tab=reviews",
                "free text is never cut at a '#'");
        assertNull(PIIBoundary.redactSecrets(null));
        // model-bound / persisted text still gets full scrubbing
        assertFalse(PIIBoundary.scrubPii(text).contains("jane@shop.test"));
    }

    @Test
    public void attributeReportsFollowTheSameRuleAsGetText() {
        WebElement field = mock(WebElement.class);
        when(field.getDomAttribute("type")).thenReturn("email");
        assertEquals(seleniumListener.reportedAttribute(field, "Email", "value", "jane@shop.test"), "jane@shop.test");
        assertEquals(seleniumListener.reportedAttribute(field, "Help", "title", "Call +1 415 555 0100"), "Call +1 415 555 0100");
        assertEquals(seleniumListener.reportedAttribute(field, "Link", "href", "https://s.test/a?session=xyz"), "https://s.test/a?session=[REDACTED]");
        assertEquals(seleniumListener.reportedAttribute(field, "Widget", "data-api-key", "k-123456789"), "********", "secret-named attribute");
        WebElement pw = mock(WebElement.class);
        when(pw.getDomAttribute("type")).thenReturn("password");
        assertEquals(seleniumListener.reportedAttribute(pw, "Login field", "value", "hunter2"), "********");
    }

    @Test
    public void fieldSwitchedFromTextToPasswordStaysMasked() {
        WebElement field = mock(WebElement.class);
        when(field.getDomAttribute("type")).thenReturn("text", "password", "text");
        assertFalse(seleniumListener.isPasswordField(field, "Display name box"));
        assertTrue(seleniumListener.isPasswordField(field, "Display name box"), "'not a password' is never remembered");
        assertTrue(seleniumListener.isPasswordField(field, "Display name box"), "'is a password' is remembered");
        verify(field, times(2)).getDomAttribute("type");
        WebElement named = mock(WebElement.class);
        assertTrue(seleniumListener.isPasswordField(named, "Account PIN"));
        verifyNoInteractions(named);   // a sensitive name needs no round trip
    }

    @Test
    public void apiCookieValuesAndAuthHeadersAreMasked() {
        APIListener l = new APIListener();
        String cookies = l.handleCookies(Map.of("JSESSIONID", "A1B2C3", "connect.sid", "s%3Axyz", "theme", "dark"));
        assertFalse(cookies.contains("A1B2C3") || cookies.contains("s%3Axyz") || cookies.contains("dark"), cookies);
        assertTrue(cookies.contains("JSESSIONID") && cookies.contains("theme"), "names are kept: " + cookies);
        String headers = l.headersToJson(new Headers(new Header("Cookie", "sid=abc"), new Header("X-API-Key", "k123456789"),
                new Header("Proxy-Authorization", "Basic Zm9v"), new Header("X-Auth-Token", "t987654321"),
                new Header("Content-Type", "application/json"))).toString();
        assertFalse(headers.contains("sid=abc") || headers.contains("k123456789") || headers.contains("Zm9v") || headers.contains("t987654321"),
                headers);
        assertTrue(headers.contains("application/json"), headers);
        assertFalse(APIListener.isSecretHeader("Content-Type"));
        assertTrue(APIListener.isSecretHeader("Set-Cookie"));
    }
}

package Ellithium.core.reporting.internal;

import com.google.gson.JsonParser;
import org.testng.annotations.Test;

import java.util.List;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class SecretMaskTest {

    @Test
    public void namesThatHoldASecret() {
        for (String name : List.of("password", "newPassword", "password_confirmation", "accessToken", "ACCESS_TOKEN", "refreshTokens",
                "X-Api-Key", "apiKey", "APIKey", "apikey", "accesstoken", "clientSecret", "Ocp-Apim-Subscription-Key", "Authorization",
                "Proxy-Authorization", "Set-Cookie", "sessionId", "JSESSIONID", "session", "cvv2", "cardNumber", "pin", "otp", "pass",
                "private_key", "X-CSRF-Token", "credentials", "secret")) {
            assertTrue(SecretMask.isSecretName(name), name);
        }
    }

    @Test
    public void namesThatOnlyLookLikeOne() {
        for (String name : List.of("shippingAddress", "opinion", "author", "authType", "tokenType", "token_type", "passwordRequired",
                "passwordPolicy", "tokenExpiresIn", "expires_in", "passCount", "passed", "compass", "key", "issueKey", "monkey", "keyword",
                "userName", "email", "cookieName", "secretary", "pinned", "", "   ", "-", "signatureType", "sessionCount")) {
            assertFalse(SecretMask.isSecretName(name), name);
        }
        assertFalse(SecretMask.isSecretName(null));
    }

    @Test
    public void jsonKeepsItsContentAndLosesItsSecrets() {
        String shown = SecretMask.body("""
                {"user":"Test User","password":"a\\"b","tokens":["x1","y2"],"credentials":{"id":7},"active":true,"passwordSet":null,
                 "price":12345678901234567890.10,"card":{"cardNumber":"4111111111111111","cvv":123},"empty":{},"list":[],"a<b":"<i>&"}""");
        for (String secret : List.of("a\\\"b", "x1", "y2", "\"id\"", "4111111111111111", "123,", "123\n")) {
            assertFalse(shown.contains(secret), secret + " in " + shown);
        }
        var json = JsonParser.parseString(shown).getAsJsonObject();
        assertEquals(json.get("user").getAsString(), "Test User");
        assertEquals(json.get("password").getAsString(), SecretMask.MASK);
        assertEquals(json.get("credentials").getAsString(), SecretMask.MASK);
        assertTrue(json.get("active").getAsBoolean() && json.get("passwordSet").isJsonNull());
        assertTrue(shown.contains("12345678901234567890.10"), "a number keeps every digit");
        assertTrue(shown.contains("\"a<b\": \"<i>&\"") && shown.contains("\"list\": []"), shown);
    }

    @Test
    public void secretsInsideAText() {
        assertEquals(SecretMask.body("user=test&password=a%20b&x=1"), "user=test&password=********&x=1");
        assertEquals(SecretMask.text("https://example.com/a?page=2&access_token=abc#1&size=3"),
                "https://example.com/a?page=2&access_token=********&size=3", "a secret can hold any sign");
        assertEquals(SecretMask.text("http://localhost:8080/login?access_token=abc&page=2"),
                "http://localhost:8080/login?access_token=********&page=2");
        assertEquals(SecretMask.text("Authorization: Bearer abcdefgh12345"), "Authorization: ******** ********");
        assertEquals(SecretMask.text("sent Bearer abcdefgh12345 to it"), "sent Bearer ******** to it");
        String madeUp = String.join(".", "eyJhbGciOiJIUzI1NiJ9", "eyJzdWIiOiIxIn0", "c2lnbmF0dXJl");
        assertEquals(SecretMask.text("id " + madeUp + " end"), "id ******** end");
        String xml = "<a:Login xmlns:a=\"urn:x\"><a:User>test</a:User><a:Password kind=\"t\">secret1</a:Password></a:Login>";
        assertEquals(SecretMask.body(xml), xml.replace("secret1", SecretMask.MASK));
        assertEquals(SecretMask.body("<in apiKey=\"k1\" size=\"2\"/>"), "<in apiKey=\"********\" size=\"2\"/>");
        assertEquals(SecretMask.body("Password is required. Time: 10:15"), "Password is required. Time: 10:15");
    }

    @Test
    public void brokenAndNestedDocuments() {
        assertFalse(SecretMask.body("{\"password\": \"abc def\", \"user\": ").contains("abc def"));
        assertFalse(SecretMask.body("{\"data\":\"{\\\"password\\\":\\\"abc1\\\"}\"}").contains("abc1"));
        assertFalse(SecretMask.body("{\"link\":\"https://example.com/?token=abc1\"}").contains("abc1"));
        assertFalse(SecretMask.body("{\"a\":1}{\"password\":\"abc1\"}").contains("abc1"), "several documents in a row");
        assertFalse(SecretMask.body("\uFEFF {\"password\":\"abc1\"}").contains("abc1"));
        assertEquals(SecretMask.body("{\"log\": \"x\", \"raw\": \\\"password\\\":\\\"abc1\\\", "),
                "{\"log\": \"x\", \"raw\": \\\"password\\\":\\\"********\\\", ");
        assertTrue(SecretMask.body("[".repeat(5_000) + "]".repeat(5_000)).length() < 100_000, "spaces must not grow with the depth");
        String deep = "[".repeat(5_000) + "{\"password\":\"abc1\"}" + "]".repeat(5_000);
        assertFalse(SecretMask.body(deep).contains("abc1"));
        assertFalse(SecretMask.body("[".repeat(50_000) + "{\"password\":\"abc1\"}").contains("abc1"));
        assertEquals(SecretMask.body(null), null);
        assertEquals(SecretMask.body("  "), "  ");
    }

    /** A long text without an end for its quote must not take minutes. */
    @Test(timeOut = 5_000)
    public void hostileTextIsReadInOneGo() {
        for (String piece : List.of("a", "\"", "a=", "<a ", "\"\\", "password=\"", "eyJ", "Bearer ", "<password>", "a.b-c:")) {
            SecretMask.text(piece.repeat(400_000 / piece.length()));
            SecretMask.body("{" + piece.repeat(400_000 / piece.length()));
        }
    }
}

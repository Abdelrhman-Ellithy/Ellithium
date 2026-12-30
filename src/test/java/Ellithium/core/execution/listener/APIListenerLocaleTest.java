package Ellithium.core.execution.listener;

import com.google.gson.JsonObject;
import org.testng.annotations.Test;

import java.util.Locale;

import static org.testng.Assert.*;

/** Credentials in logged API traffic stay masked under a Turkish default locale, where "AUTHORIZATION".toLowerCase() has a dotless i. */
public class APIListenerLocaleTest {

    @Test
    public void upperCaseSensitiveKeysAreMaskedUnderTurkishLocale() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            APIListener l = new APIListener();
            String uri = l.obfuscateUri("https://api.test/v1/items?AUTHORIZATION=abc123&page=2");
            assertTrue(uri.contains("AUTHORIZATION=********"), uri);
            assertFalse(uri.contains("abc123"), uri);
            JsonObject body = new JsonObject();
            body.addProperty("PASSWORD", "hunter2");
            body.addProperty("Title", "ok");
            JsonObject masked = l.obfuscateJson(body);
            assertEquals(masked.get("PASSWORD").getAsString(), "********");
        } finally {
            Locale.setDefault(saved);
        }
    }
}

package Ellithium.Utilities.ai;

import com.sun.net.httpserver.HttpServer;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.*;

/**
 * Provider call discipline (ProviderHttp): authorisation rejections are remembered, Retry-After is honoured, interrupts survive, bodies
 * are clipped, fences stripped. A loopback HTTP server stands in for the LLM endpoint (no LLM is called).
 */
public class ProviderHttpTest {

    private HttpServer server;

    @AfterMethod(alwaysRun = true)
    public void stop() {
        if (server != null) server.stop(0);
        server = null;
    }

    private String serve(int status, String retryAfter, String body, AtomicInteger hits) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            if (retryAfter != null) ex.getResponseHeaders().add("Retry-After", retryAfter);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @Test
    public void retryAfterParsesSecondsAndHttpDatesAndClamps() {
        long now = System.currentTimeMillis();
        assertEquals(ProviderHttp.retryAfterMillis("2", now), 2_000L);
        assertEquals(ProviderHttp.retryAfterMillis("100000", now), ProviderHttp.MAX_RETRY_AFTER_MS);
        assertEquals(ProviderHttp.retryAfterMillis("-5", now), 0L);
        assertEquals(ProviderHttp.retryAfterMillis("soon", now), -1L);
        assertEquals(ProviderHttp.retryAfterMillis(null, now), -1L);
        String date = ZonedDateTime.now(java.time.ZoneOffset.UTC).plusSeconds(3).format(DateTimeFormatter.RFC_1123_DATE_TIME);
        long ms = ProviderHttp.retryAfterMillis(date, now);
        assertTrue(ms > 1_000 && ms <= 4_000, String.valueOf(ms));
    }

    @Test
    public void rejectedKeyIsNotResent() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String url = serve(401, null, "{\"error\":\"bad key\"}", hits);
        OpenAICompatibleProvider p = new OpenAICompatibleProvider(url, "k", "m");
        assertNull(p.ask("s", "u"));
        assertNull(p.ask("s", "u"));
        assertNull(new AnthropicProvider(url, "k", "m").ask("s", "u"));
        assertEquals(hits.get(), 2, "the second OpenAI-compatible call is skipped after 401 (Anthropic has its own gate: one call)");
    }

    @Test
    public void retryAfterIsHonouredBeforeTheNextCall() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String url = serve(429, "1", "{}", hits);
        OpenAICompatibleProvider p = new OpenAICompatibleProvider(url, "k", "m");
        assertNull(p.ask("s", "u"));
        long t0 = System.nanoTime();
        assertNull(p.ask("s", "u"));
        long waited = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(waited >= 800, "the provider asked for 1 s: waited " + waited + " ms");
        assertEquals(hits.get(), 2);
    }

    @Test
    public void interruptIsKeptForTheCaller() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String url = serve(200, null, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}", hits);
        OpenAICompatibleProvider p = new OpenAICompatibleProvider(url, "k", "m");
        Thread.currentThread().interrupt();
        try {
            p.ask("s", "u");
            assertTrue(Thread.interrupted(), "the interrupt must survive the provider call");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void answersAreUnfencedAndBodiesClipped() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String url = serve(200, null, "{\"choices\":[{\"message\":{\"content\":\"```json\\n{\\\"a\\\":1}\\n```\"}}]}", hits);
        assertEquals(new OpenAICompatibleProvider(url, "k", "m").ask("s", "u"), "{\"a\":1}");
        String big = "x".repeat(5_000);
        assertTrue(ProviderHttp.clip(big).length() < 700);
        assertTrue(ProviderHttp.clip(big).endsWith("[5000 chars]"));
        assertEquals(ProviderHttp.clip(null), "");
    }

    @Test
    public void providerNameIsLocaleIndependent() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            // "GEMINI".toLowerCase() in Turkish is "gemını": the factory used to fall through to the OpenAI-compatible provider
            assertTrue(LLMProviderFactory.createProvider("GEMINI", null, "k", "m") instanceof GeminiProvider);
            assertTrue(LLMProviderFactory.createProvider("ANTHROPIC", null, "k", "m") instanceof AnthropicProvider);
        } finally {
            Locale.setDefault(saved);
        }
    }
}

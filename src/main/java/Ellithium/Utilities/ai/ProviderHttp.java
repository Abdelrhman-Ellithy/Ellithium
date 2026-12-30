package Ellithium.Utilities.ai;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Call discipline shared by the built-in LLM providers: request timeouts that never outlive the heal a call serves, one memo of an
 * authorisation rejection (HTTP 401/403: later calls in the run are skipped instead of resent), {@code Retry-After} honoured on HTTP
 * 429/503 (the next call waits for it, but only within what is left of the heal's budget), response bodies clipped before they reach a
 * DEBUG log, and the one markdown-fence stripper.
 */
final class ProviderHttp {
    private ProviderHttp() {}

    /** Longest response body written to a DEBUG log line. */
    static final int DEBUG_BODY_MAX = 600;
    /** Longest Retry-After wait honoured. */
    static final long MAX_RETRY_AFTER_MS = 60_000L;

    /** {@code defaultMs}, never past the deadline of the heal this call serves (at least 1 s); outside a heal the default. */
    static Duration requestTimeout(long defaultMs) {
        long remaining = Ellithium.core.ai.context.HealingContext.currentRemainingMillis();
        return Duration.ofMillis(Math.max(1_000L, Math.min(defaultMs, remaining)));
    }

    /** Text without the markdown code fence (```json ... ```) a model sometimes wraps its answer in. */
    static String stripMarkdownFences(String text) {
        if (text == null) return null;
        String trimmed = text.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline != -1) trimmed = trimmed.substring(firstNewline + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.lastIndexOf("```")).trim();
        }
        return trimmed;
    }

    /** A response body as written to a DEBUG log: at most {@link #DEBUG_BODY_MAX} characters. */
    static String clip(String body) {
        if (body == null) return "";
        return body.length() <= DEBUG_BODY_MAX ? body : body.substring(0, DEBUG_BODY_MAX) + "... [" + body.length() + " chars]";
    }

    /** Retry-After in milliseconds (delta seconds or an HTTP date), clamped to [0, {@link #MAX_RETRY_AFTER_MS}]; -1 when absent or invalid. */
    static long retryAfterMillis(String header, long nowMillis) {
        if (header == null || header.isBlank()) return -1L;
        String h = header.trim();
        try {
            long seconds = Long.parseLong(h);
            return Math.max(0L, Math.min(MAX_RETRY_AFTER_MS, seconds * 1_000L));
        } catch (NumberFormatException notSeconds) {
            try {
                long at = ZonedDateTime.parse(h, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
                return Math.max(0L, Math.min(MAX_RETRY_AFTER_MS, at - nowMillis));
            } catch (RuntimeException notDate) {
                return -1L;
            }
        }
    }

    /** One provider's call gate (thread-safe). */
    static final class Gate {
        private final String name;
        private volatile boolean authRejected;
        private volatile long notBeforeMillis;

        Gate(String name) {
            this.name = name;
        }

        /**
         * Whether a call may be sent now: false after an authorisation rejection, or when a Retry-After wait would outlive the heal; a
         * shorter wait is slept here (false when interrupted, with the interrupt kept).
         */
        boolean mayCall() {
            if (authRejected) {
                Reporter.log(name + ": skipped — an earlier call was rejected (HTTP 401/403); check the API key and model access", LogLevel.DEBUG);
                return false;
            }
            long wait = notBeforeMillis - System.currentTimeMillis();
            if (wait <= 0) return true;
            if (wait > Ellithium.core.ai.context.HealingContext.currentRemainingMillis()) {
                Reporter.log(name + ": skipped — the provider asked to retry after " + wait + " ms, beyond this heal's budget", LogLevel.DEBUG);
                return false;
            }
            try {
                Thread.sleep(wait);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /** Records what a response says about later calls (401/403 rejection, 429/503 Retry-After). */
        void note(HttpResponse<?> response) {
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                if (!authRejected) {
                    Reporter.log(name + " rejected the key or model (HTTP " + status + ") — further calls in this run are skipped", LogLevel.ERROR);
                }
                authRejected = true;
            } else if (status == 429 || status == 503) {
                long now = System.currentTimeMillis();
                long ms = retryAfterMillis(response.headers().firstValue("Retry-After").orElse(null), now);
                if (ms > 0) notBeforeMillis = Math.max(notBeforeMillis, now + ms);
            }
        }

        boolean isAuthRejected() {
            return authRejected;
        }
    }
}

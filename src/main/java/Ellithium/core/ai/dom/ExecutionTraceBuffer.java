package Ellithium.core.ai.dom;

import Ellithium.core.ai.models.RecordedInteraction;
import Ellithium.core.ai.security.PIIBoundary;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Per-thread 10-step ring buffer of user/browser interactions captured immediately
 * prior to element failures so Tier 3 receives scrubbed workflow context.
 *
 * <p>All values are redacted via {@link DataScrubber} and sensitive-field heuristics
 * at capture time so raw typed secrets, tokens, or PII never reside in the buffer or prompts.
 * Call {@link #clear()} on driver/test teardown to prevent {@link ThreadLocal} leaks across
 * pooled runner threads.</p>
 */
public final class ExecutionTraceBuffer {

    public static final int MAX_STEPS = 10;

    private static final int MAX_DATA_LEN = 60;
    private static final int MAX_LOCATOR_LEN = 90;
    private static final int MAX_PROMPT_CHARS = 1200;

    private static final ThreadLocal<ArrayDeque<RecordedInteraction>> TRACE = new ThreadLocal<>();

    private ExecutionTraceBuffer() {}

    /**
     * Records an interaction emitted from a WebDriver listener hook with bounded {@link StackWalker}
     * inspection and zero extra WebDriver round-trips.
     */
    public static void recordFromListener(String actionType, String locator, String rawData) {
        String callerAction = ActionStackResolver.extractActionFromCurrentStack(12);
        String elementName = (callerAction != null && !"unknown".equalsIgnoreCase(callerAction))
                ? callerAction
                : "";
        record(actionType, locator, rawData, elementName, "");
    }

    /**
     * Records an interaction emitted from a WebDriver listener hook with zero extra
     * WebDriver round-trips, resolving logical action names via {@link ActionStackResolver}.
     */
    public static void recordFromListener(String actionType,
                                          String locator,
                                          String rawData,
                                          StackTraceElement[] stack) {
        String callerAction = ActionStackResolver.extractAction(stack);
        String elementName = (callerAction != null && !"unknown".equalsIgnoreCase(callerAction))
                ? callerAction
                : "";
        record(actionType, locator, rawData, elementName, "");
    }

    /**
     * Scrubs and appends an interaction to the current thread's bounded ring buffer.
     */
    public static void record(String actionType,
                              String locator,
                              String rawData,
                              String elementName,
                              String tagName) {
        String safeAction = sanitizeSimple(actionType, 24);
        if (safeAction.isEmpty()) return;

        String safeLoc = scrubLocatorOrUrl(locator, MAX_LOCATOR_LEN);
        String safeName = sanitizeSimple(PIIBoundary.scrubPii(elementName), 48);
        String safeTag = sanitizeSimple(tagName, 24);
        String safeData = scrubDataValue(safeAction, rawData, safeLoc, safeName);

        ArrayDeque<RecordedInteraction> q = TRACE.get();
        if (q == null) {
            q = new ArrayDeque<>(MAX_STEPS + 1);
            TRACE.set(q);
        }
        while (q.size() >= MAX_STEPS) {
            q.removeFirst();
        }
        q.addLast(new RecordedInteraction(safeAction, safeLoc, safeData, safeName, safeTag));
    }

    /** Returns an immutable oldest-to-newest snapshot of recent steps on this thread. */
    public static List<RecordedInteraction> snapshot() {
        ArrayDeque<RecordedInteraction> q = TRACE.get();
        if (q == null || q.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(q));
    }

    /** Formats up to {@link #MAX_STEPS} scrubbed interactions for Tier 3 LLM prompt injection. */
    public static String formatForPrompt() {
        List<RecordedInteraction> steps = snapshot();
        if (steps.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (RecordedInteraction step : steps) {
            StringBuilder line = new StringBuilder();
            line.append(idx++).append(". ").append(step.getActionType().toUpperCase(Locale.ROOT));
            if (step.getLocator() != null && !step.getLocator().isBlank()) {
                line.append(" target=").append(step.getLocator());
            }
            if (step.getElementName() != null && !step.getElementName().isBlank()) {
                line.append(" ctx=").append(step.getElementName());
            }
            if (step.getTagName() != null && !step.getTagName().isBlank()) {
                line.append(" via=").append(step.getTagName());
            }
            if (step.getData() != null && !step.getData().isBlank()) {
                line.append(" data=\"").append(step.getData()).append('"');
            }
            if (sb.length() + line.length() + 1 > MAX_PROMPT_CHARS) break;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    public static int size() {
        ArrayDeque<RecordedInteraction> q = TRACE.get();
        return q != null ? q.size() : 0;
    }

    /** Clears and removes the ThreadLocal buffer to prevent state bleed across pooled threads. */
    public static void clear() {
        ArrayDeque<RecordedInteraction> q = TRACE.get();
        if (q != null) {
            q.clear();
        }
        TRACE.remove();
    }

    private static boolean isSensitiveTarget(String locator, String elementName) {
        return PIIBoundary.isSensitiveFieldName(locator) || PIIBoundary.isSensitiveFieldName(elementName);
    }

    private static String scrubDataValue(String safeAction, String rawData, String safeLoc, String safeName) {
        if (rawData == null || rawData.isEmpty()) return "";
        if (isSensitiveTarget(safeLoc, safeName)) {
            return "[REDACTED_SECRET]";
        }
        if ("sendkeys".equalsIgnoreCase(safeAction)
                || "senddata".equalsIgnoreCase(safeAction)
                || "type".equalsIgnoreCase(safeAction)) {
            return "[REDACTED_INPUT]";   // no length: a password's length is a secret too
        }
        String scrubbed = PIIBoundary.scrubPii(rawData);
        if (scrubbed == null) return "";
        return sanitizeSimple(PIIBoundary.maskLongDigitRuns(scrubbed), MAX_DATA_LEN);
    }

    private static String scrubLocatorOrUrl(String value, int maxLen) {
        if (value == null || value.isBlank()) return "";
        return sanitizeSimple(PIIBoundary.scrubPii(PIIBoundary.redactUrl(value)), maxLen);
    }

    private static String sanitizeSimple(String value, int maxLen) {
        return PIIBoundary.singleLine(value, maxLen);
    }
}

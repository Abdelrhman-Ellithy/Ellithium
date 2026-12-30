package Ellithium.core.ai.internal;

/**
 * Locates the JSON value inside a language model's answer. <b>Internal:</b> not part of Ellithium's public API.
 *
 * <p>Models sometimes wrap the requested JSON in a markdown fence ({@code ```json ... ```}), put a sentence before or after it, or both.
 * {@link #extract} returns the first complete top-level JSON object or array in the text, found by string-aware bracket matching (braces
 * inside JSON strings, escaped quotes and nested values are respected). A truncated answer (an object that never closes) yields null, so
 * the caller treats it as no answer instead of guessing.</p>
 */
public final class LlmJson {
    private LlmJson() {}

    /** Longest answer scanned (a bracket scan over a larger text is not worth it: such an answer is not a decision). */
    static final int MAX_SCAN_CHARS = 1_000_000;

    /**
     * The first complete JSON object in {@code text}, else the first complete JSON array (prose such as "candidate [3]" must not win over
     * the object that follows it); null when there is none or the first one never closes (truncated answer).
     */
    public static String extract(String text) {
        if (text == null) return null;
        int n = Math.min(text.length(), MAX_SCAN_CHARS);
        String object = first(text, n, '{');
        return object != null ? object : first(text, n, '[');
    }

    /** Start positions tried per bracket kind: a real answer closes within the first few; adversarial text cannot make the scan quadratic. */
    static final int MAX_STARTS = 64;

    private static String first(String text, int n, char open) {
        int tried = 0;
        for (int start = text.indexOf(open); start >= 0 && start < n && tried++ < MAX_STARTS; start = text.indexOf(open, start + 1)) {
            int end = matchingEnd(text, start, n);
            if (end > start) return text.substring(start, end + 1);
            if (end == -2) return null;            // the first such value never closes: truncated
        }
        return null;
    }

    /** Index of the bracket closing the value opened at {@code start}; -2 when the text ends first; -1 when the brackets do not pair. */
    private static int matchingEnd(String s, int start, int n) {
        char[] stack = new char[64];
        int depth = 0;
        boolean inString = false, escaped = false;
        for (int i = start; i < n; i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '{', '[' -> {
                    if (depth == stack.length) stack = java.util.Arrays.copyOf(stack, depth * 2);
                    stack[depth++] = c == '{' ? '}' : ']';
                }
                case '}', ']' -> {
                    if (depth == 0 || stack[depth - 1] != c) return -1;
                    if (--depth == 0) return i;
                }
                default -> { }
            }
        }
        return -2;
    }
}

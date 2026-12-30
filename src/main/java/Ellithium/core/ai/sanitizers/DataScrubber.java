package Ellithium.core.ai.sanitizers;

/**
 * Scrubs personal data, credentials and injection phrases from text before it reaches an LLM, a report or a file.
 *
 * <p>Kept for compatibility: the rules live in the one authority, {@link Ellithium.core.ai.security.PIIBoundary#scrubPii}.</p>
 */
public class DataScrubber {

    /**
     * Scrubs sensitive data from the given text content.
     *
     * @param content The raw text/DOM content to sanitize
     * @return Sanitized content with PII and credentials masked
     */
    public static String scrub(String content) {
        return Ellithium.core.ai.security.PIIBoundary.scrubPii(content);
    }
}

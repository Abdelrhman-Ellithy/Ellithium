package Ellithium.core.ai.reporting;

/**
 * The BDD step the current thread is executing (keyword + text, e.g. "When the user saves the order"), set by the Cucumber listener,
 * so a heal made during the step is reported with the intent of the step that needed it. Empty outside Cucumber runs.
 */
public final class BddStepContext {
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private BddStepContext() {}

    /** Records the step now running on this thread. */
    public static void set(String step) {
        if (step == null || step.isBlank()) CURRENT.remove();
        else CURRENT.set(step.strip());
    }

    /** Forgets the step (scenario finished). */
    public static void clear() {
        CURRENT.remove();
    }

    /** The step running on this thread, or null. */
    public static String current() {
        return CURRENT.get();
    }

    /**
     * The step as written to reports and files: quoted parameter values, e-mail addresses and numbers (often personal data in test steps)
     * are replaced by placeholders, so a report never stores them. Null stays null. Rules: {@link Ellithium.core.ai.security.PIIBoundary}.
     */
    static String redacted(String step) {
        return Ellithium.core.ai.security.PIIBoundary.redactStepText(step);
    }
}

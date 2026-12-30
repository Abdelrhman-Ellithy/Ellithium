package Ellithium.Utilities.interactions;

import Ellithium.core.ai.context.HealingContext;
import Ellithium.core.ai.reporting.BddStepContext;
import Ellithium.core.ai.models.HealOutcome;
import Ellithium.core.ai.models.HealingRequest;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What the failing action itself knows about its target, recorded by the action entry points of this package and handed to the
 * healer through the healing context's metadata map (keys {@code intent.*}). The healer reads it only when there is no baseline.
 *
 * <p>Typed text is never stored: only its inferred kind (email, phone, number, date, url, text) leaves the action. Option text of a
 * dropdown action and the attribute name of an attribute read are stored as given, because they identify the control, not user data.
 */
final class CallSiteIntent {
    private CallSiteIntent() {}

    static final String PAYLOAD_KIND = "intent.payloadKind";
    static final String OPTION_TEXT = "intent.optionText";
    static final String OPTION_VALUE = "intent.optionValue";
    static final String ATTRIBUTE = "intent.attribute";
    static final String BDD_STEP = "intent.bddStep";
    static final String FIELD = "intent.field";
    static final String CALLER = "intent.caller";
    /** Marks a context that only carries intent (it is not a heal in progress); must equal the healer's carrier key. */
    static final String CARRIER = "intent.carrier";
    /** Holder the healer fills with the caller's frame path when it healed inside a child frame; must equal the healer's key. */
    static final String FRAME_RETURN = "intent.frameReturn";

    /**
     * Depth of the action wrappers (click, type, read, select, probes, value waits) running on this thread, and the frame path to return
     * to after them. Both are set only inside an action and removed when the outermost one ends (no per-thread residue).
     */
    private static final ThreadLocal<int[]> ACTION_DEPTH = new ThreadLocal<>();
    private static final ThreadLocal<java.util.List<Long>> RETURN_AFTER_ACTION = new ThreadLocal<>();

    private static final ThreadLocal<Map<String, Object>> PENDING = new ThreadLocal<>();

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]{2,}$");
    private static final Pattern URL = Pattern.compile("^(?i)(https?://|www\\.)\\S+$");
    private static final Pattern NUMBER = Pattern.compile("^[-+]?\\d+([.,]\\d+)?$");
    private static final Pattern PHONE = Pattern.compile("^\\+?[\\d\\s().-]{7,20}$");
    private static final Pattern DATE = Pattern.compile("^(\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}|\\d{1,2}[-/.]\\d{1,2}[-/.]\\d{2,4})$");

    /** Coarse kind of a typed value; the value itself is not kept. */
    static String payloadKind(CharSequence value) {
        if (value == null) return null;
        String v = value.toString().trim();
        if (v.isEmpty()) return null;
        if (EMAIL.matcher(v).matches()) return "email";
        if (URL.matcher(v).matches()) return "url";
        if (DATE.matcher(v).matches()) return "date";
        if (NUMBER.matcher(v).matches()) return "number";
        if (PHONE.matcher(v).matches() && v.chars().filter(Character::isDigit).count() >= 7) return "phone";
        return "text";
    }

    /**
     * Records intent entries for any heal triggered on this thread until {@link #restore}; returns the entries it replaced. Used as
     * push / try / finally restore so the action's call stack (which the healer reads) stays exactly as it was.
     */
    static Map<String, Object> push(Map<String, Object> entries) {
        Map<String, Object> previous = PENDING.get();
        PENDING.set(entries);
        return previous;
    }

    /** Restores the entries {@link #push} replaced. */
    static void restore(Map<String, Object> previous) {
        if (previous == null) PENDING.remove(); else PENDING.set(previous);
    }

    static Map<String, Object> entry(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        if (value != null) m.put(key, value);
        return m;
    }

    /** Heals with the recorded intent, the BDD step and the caller's names bound into the healing context's metadata. */
    static HealOutcome heal(Ellithium.core.ai.spi.ElementHealingPort port, HealingRequest request) {
        // a heal already in progress on this thread keeps its own context (a nested lookup runs inside it, as it always did)
        if (HealingContext.isBound() && !Boolean.TRUE.equals(HealingContext.current().metadata().get(CARRIER))) return port.heal(request);
        Map<String, Object> meta = new HashMap<>();
        Map<String, Object> pending = PENDING.get();
        if (pending != null) meta.putAll(pending);
        String step = BddStepContext.current();
        if (step != null && !step.isBlank()) meta.put(BDD_STEP, step);
        if (request.fieldName() != null && !request.fieldName().isBlank() && !"unknown".equals(request.fieldName())) meta.put(FIELD, request.fieldName());
        if (request.callerMethod() != null && !request.callerMethod().isBlank() && !"unknown".equals(request.callerMethod())) meta.put(CALLER, request.callerMethod());
        // the frame-return holder matters only inside an action scope (a lookup outside one stays where its element lives); with nothing
        // to carry and no action running, the heal runs without a context, as it always did
        int[] scope = ACTION_DEPTH.get();
        boolean inAction = scope != null && scope[0] > 0;
        if (meta.isEmpty() && !inAction) return port.heal(request);
        java.util.concurrent.atomic.AtomicReference<java.util.List<Long>> frameReturn = new java.util.concurrent.atomic.AtomicReference<>();
        if (inAction) meta.put(FRAME_RETURN, frameReturn);
        meta.put(CARRIER, Boolean.TRUE);
        HealingContext ctx = HealingContext.of(null, null, request.brokenLocator(), request.actionType(), 0L, meta);
        HealOutcome outcome = HealingContext.getWith(ctx, () -> port.heal(request));
        // healed inside a child frame during an action: the action runs there, then the caller is returned to its own frame;
        // outside an action (findWebElement, waits) the driver stays in the frame where the returned element lives
        int[] depth = ACTION_DEPTH.get();
        if (frameReturn.get() != null && depth != null && depth[0] > 0 && RETURN_AFTER_ACTION.get() == null) RETURN_AFTER_ACTION.set(frameReturn.get());
        return outcome;
    }

    /** An action wrapper starts (nested wrappers count once). Pair every call with {@link #exitAction} in a finally block. */
    static void enterAction() {
        int[] depth = ACTION_DEPTH.get();
        if (depth == null) ACTION_DEPTH.set(new int[]{1});
        else depth[0]++;
    }

    /**
     * An action wrapper ends: the outermost one returns the driver to the caller's frame when a heal during the action was found in
     * another document of the page, and clears this thread's state.
     */
    static void exitAction(org.openqa.selenium.WebDriver driver) {
        int[] depth = ACTION_DEPTH.get();
        if (depth == null) return;
        if (--depth[0] > 0) return;
        java.util.List<Long> back = RETURN_AFTER_ACTION.get();
        RETURN_AFTER_ACTION.remove();
        ACTION_DEPTH.remove();
        if (back == null || driver == null) return;
        Ellithium.core.execution.listener.seleniumListener.suppressLogging();
        try {
            driver.switchTo().defaultContent();
            for (Long i : back) driver.switchTo().frame(i.intValue());
        } catch (org.openqa.selenium.WebDriverException e) {
            // the caller's frame went away with the action (navigation): the top document is the best place to continue
            try { driver.switchTo().defaultContent(); } catch (org.openqa.selenium.WebDriverException ignored) { }
        } finally {
            Ellithium.core.execution.listener.seleniumListener.resumeLogging();
        }
    }

    /** Test hook: whether this thread holds action-scope state (it must not once the outermost action ended). */
    static boolean hasActionState() {
        return ACTION_DEPTH.get() != null || RETURN_AFTER_ACTION.get() != null;
    }
}

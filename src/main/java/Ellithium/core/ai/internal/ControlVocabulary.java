package Ellithium.core.ai.internal;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The one vocabulary of interactive controls used by the Java side of the healing stack. <b>Internal:</b> not part of Ellithium's
 * public API.
 *
 * <p>Built from one base ({@link #NATIVE_CONTROL_TAGS}, {@link #CORE_CONTROL_ROLES}) and named in ARIA 1.2 / HTML-AAM role terms (the
 * computed roles of {@code BrowserScripts.AX_CORE_JS}). The variants below are deliberately not merged: each is a trained or calibrated
 * decision input whose exact membership the warm and cold scorers were fitted with, so merging them would move healing results. Every
 * variant states its consumer. The JavaScript selectors inside the candidate harvest (its interactive selector, the interactive-descendant
 * count of the structural signature) belong to the harvested feature definition and stay in that script.</p>
 */
public final class ControlVocabulary {
    private ControlVocabulary() {}

    // ───────────────────────── base ─────────────────────────

    /** Native form and link controls. */
    public static final Set<String> NATIVE_CONTROL_TAGS = Set.of("a", "button", "input", "select", "textarea");

    /** Roles of a control one acts on directly (button, link, text entry, combobox, menu item, tab). */
    public static final Set<String> CORE_CONTROL_ROLES = Set.of("button", "link", "textbox", "combobox", "menuitem", "tab");

    // ───────────────────────── variants (exact memberships the scorers were fitted with) ─────────────────────────

    /** Tier 2 (EnsembleHealer): a baseline that names an interactive element (native controls and summary). */
    public static final Set<String> BASELINE_CONTROL_TAGS = with(NATIVE_CONTROL_TAGS, "summary");

    /** Tier 2 (EnsembleHealer): roles of an interactive baseline (core roles and the toggles checkbox / radio / switch). */
    public static final Set<String> BASELINE_CONTROL_ROLES = with(CORE_CONTROL_ROLES, "checkbox", "radio", "switch");

    /** Cold start (ColdIntent): elements a heal without a baseline may act on (native controls, option, summary, label). */
    public static final Set<String> COLD_TARGET_TAGS = with(NATIVE_CONTROL_TAGS, "option", "summary", "label");

    /** Cold start (ColdIntent): interactive roles (widgets, composite items, grid cells and rows, range widgets). */
    public static final Set<String> COLD_TARGET_ROLES = with(CORE_CONTROL_ROLES, "menuitemcheckbox", "menuitemradio", "checkbox", "radio",
            "switch", "option", "treeitem", "searchbox", "gridcell", "row", "slider", "spinbutton");

    /**
     * Cold start (ColdIntent / BaselineStore word pool): computed widget roles that may stand in for a missing explicit role. Structural
     * roles (row, cell, listitem, heading, landmarks) never do.
     */
    public static final Set<String> AX_WIDGET_ROLES = with(CORE_CONTROL_ROLES, "checkbox", "radio", "switch", "menuitemcheckbox",
            "menuitemradio", "option", "treeitem", "listbox", "searchbox", "slider", "spinbutton", "gridcell");

    /** Orchestrator (InteractiveElements.TAGS): tags accepted as a click target, incl. interactive table / list content. */
    public static final Set<String> ACTION_TARGET_TAGS = with(NATIVE_CONTROL_TAGS, "option", "label", "summary", "td", "th", "tr", "li");

    /** Orchestrator (InteractiveElements.ROLES): roles accepted as a click target. */
    public static final Set<String> ACTION_TARGET_ROLES = Set.of("button", "link", "menuitem", "menuitemcheckbox", "menuitemradio", "tab",
            "option", "checkbox", "radio", "switch", "treeitem", "gridcell", "cell", "row", "columnheader", "rowheader", "listbox", "combobox",
            "slider", "spinbutton");   // no textbox: a text field is never a click drill-down target

    /** Text entry targets (InteractiveElements.TEXT_INPUT_TAGS / TEXT_INPUT_ROLES). */
    public static final Set<String> TEXT_INPUT_TAGS = Set.of("input", "textarea");
    public static final Set<String> TEXT_INPUT_ROLES = Set.of("textbox", "searchbox", "combobox", "gridcell", "cell");

    /** Tier 1 (BaselineStore) shadow-root candidates. */
    public static final String SHADOW_CANDIDATE_CSS = "input,button,select,textarea,a,label,[role='button'],[role='link'],[role='textbox'],"
            + "[role='checkbox'],[role='radio'],[role='tab'],[role='menuitem'],[data-testid]";

    /** Tier 2 (EnsembleHealer) shadow-root candidates: Tier 1's plus form. */
    public static final String SHADOW_CANDIDATE_CSS_WITH_FORM = "input,button,select,textarea,a,form,label,[role='button'],[role='link'],"
            + "[role='textbox'],[role='checkbox'],[role='radio'],[role='tab'],[role='menuitem'],[data-testid]";

    private static Set<String> with(Set<String> base, String... more) {
        LinkedHashSet<String> s = new LinkedHashSet<>(base);
        java.util.Collections.addAll(s, more);
        return Set.copyOf(s);
    }
}

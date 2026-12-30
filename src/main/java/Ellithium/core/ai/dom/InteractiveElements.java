package Ellithium.core.ai.dom;

import java.util.Locale;
import java.util.Set;

/**
 * Single source of truth for "what is an interactive element" and "what kind of action is this".
 *
 * <p>Shared by the interaction-recovery layer ({@code InteractionRecovery}) and the healing
 * orchestrator ({@code HealingOrchestrator}) so the interactive-element vocabulary and the
 * action-classification predicates are defined exactly once. Leaf class — depends only on the JDK.
 */
public final class InteractiveElements {

    private InteractiveElements() {
    }

    /** Tags that are natively interactive or interactive tabular/list content. */
    public static final Set<String> TAGS = Ellithium.core.ai.internal.ControlVocabulary.ACTION_TARGET_TAGS;

    /** W3C ARIA 1.2 roles that mark an element interactive or composite widget. */
    public static final Set<String> ROLES = Ellithium.core.ai.internal.ControlVocabulary.ACTION_TARGET_ROLES;

    /** CSS matching any interactive descendant — used to drill into a matched container. */
    public static final String DESCENDANT_CSS =
            "button, a, input, select, textarea, [role='button'], [role='link'], "
            + "[role='menuitem'], [role='tab'], [role='checkbox'], [role='radio'], "
            + "[role='gridcell'], [role='cell'], [role='row'], td, th, summary";

    /** XPath for the nearest interactive ancestor — used to drill up from a matched inner node. */
    public static final String ANCESTOR_XPATH =
            "./ancestor::*[self::a or self::button or self::input or @role='button' or @role='link'][1]";

    /** Priority-ordered inner interactive targets when a matched element is a container. */
    public static final String[] INNER_SELECTORS = {
            "button[type='submit']", "input[type='submit']", "button", "input[type='button']", "a", "input"
    };

    /** Actions that semantically perform a click/tap/press/hover. */
    public static boolean isClickLikeAction(String actionType) {
        if (actionType == null || actionType.equals("unknown")) return false;
        String lower = actionType.toLowerCase(Locale.ROOT);
        return lower.contains("click") || lower.contains("tap")
                || lower.contains("press") || lower.contains("hover");
    }

    /** Plain native clicks eligible for a JS-click fallback (excludes double/right/hover/JS clicks). */
    public static boolean isPlainClick(String actionType) {
        return "clickOnElement".equals(actionType) || "clickOnMultipleElements".equals(actionType);
    }

    /** Dropdown actions run through Selenium's {@code Select} (selectDropdownBy*, deselectDropdownBy*, deselectAll): they need a {@code <select>}. */
    public static boolean isNativeSelectAction(String actionType) {
        if (actionType == null) return false;
        String lower = actionType.toLowerCase(Locale.ROOT);
        return lower.contains("dropdown") || lower.equals("deselectall");
    }

    /** Actions that require an editable/input target (sendData, clearElement, setText, type, uploadFile). */
    public static boolean isTextInputAction(String actionType) {
        if (actionType == null || actionType.equals("unknown")) return false;
        String lower = actionType.toLowerCase(Locale.ROOT);
        if (lower.startsWith("get") || lower.startsWith("is") || lower.startsWith("wait") || lower.contains("read")) {
            return false;
        }
        return lower.contains("senddata") || lower.contains("sendkeys") || lower.contains("clear")
                || lower.contains("settext") || lower.contains("type")
                || lower.contains("upload") || lower.contains("fill");
    }

    /** Tags that accept text input natively. */
    public static final Set<String> TEXT_INPUT_TAGS = Ellithium.core.ai.internal.ControlVocabulary.TEXT_INPUT_TAGS;

    /** Roles that represent text inputs or editable cell structures. */
    public static final Set<String> TEXT_INPUT_ROLES = Ellithium.core.ai.internal.ControlVocabulary.TEXT_INPUT_ROLES;

    /** Priority-ordered inner editable targets when a matched element is a container. */
    public static final String[] INNER_TEXT_SELECTORS = {
            "input:not([type='hidden']):not([type='submit']):not([type='button'])",
            "textarea",
            "[contenteditable='true']",
            "[contenteditable]:not([contenteditable='false'])",
            "[role='textbox']",
            "[role='searchbox']"
    };

    /**
     * Canonical label/control bridge (single implementation, shared by every tier). READ on a control resolves to its
     * label; CHECK/TYPE on a label resolves to the enclosed or {@code for=} control; CLICK on a label resolves to the
     * control only when it is displayed and enabled (radio/checkbox: unless hidden while the label is visible).
     */
    public static org.openqa.selenium.WebElement bridgeLabelControl(org.openqa.selenium.WebElement element, String actionType, org.openqa.selenium.WebDriver driver) {
        if (element == null) return null;
        if (driver instanceof org.openqa.selenium.JavascriptExecutor js && Ellithium.core.ai.DriverProfile.detect(driver).supportsDomJs()) {
            try {
                Object raw = js.executeScript(BRIDGE_FACTS_JS, element);
                if (raw instanceof java.util.Map<?, ?> facts) return bridgeFromFacts(element, actionType, facts);
            } catch (RuntimeException ignored) {
                // the page could not run the script: the element-by-element path below decides
            }
        }
        return bridgeSequential(element, actionType, driver);
    }

    /**
     * The structural facts {@link #bridgeLabelControl} needs, in one script (each with the DOM semantics of the WebDriver call it
     * replaces): the tag; for a label, its first enclosed control (CSS "input, select, textarea" in document order) or else the element
     * its {@code for} names (the document's first element with that id) and that control's {@code type} property; the single control
     * whose {@code aria-labelledby} names this element's id; for an input, its nearest ancestor label and the document's first label whose
     * {@code for} equals its id. Visibility / enabled state are NOT read here: they keep WebDriver's own isDisplayed / isEnabled.
     */
    static final String BRIDGE_FACTS_JS = """
            var e = arguments[0], tag = (e.tagName || '').toLowerCase(), out = {tag: tag};
            if (tag === 'label') {
              var t = e.querySelector('input, select, textarea');
              if (!t) { var f = e.getAttribute('for'); if (f && f.trim()) t = document.getElementById(f); }
              out.target = t || null;
              out.targetType = t && t.type != null ? String(t.type) : null;
            }
            var id = e.getAttribute('id');
            if (id && /^[A-Za-z0-9_:.\\-]{1,80}$/.test(id)) {
              var refs = document.querySelectorAll("[aria-labelledby~='" + id + "']"), only = null, many = false;
              var ROLES = {textbox:1, searchbox:1, combobox:1, checkbox:1, radio:1, 'switch':1, listbox:1};
              for (var i = 0; i < refs.length; i++) {
                var r = refs[i], rt = (r.tagName || '').toLowerCase(), rr = (r.getAttribute('role') || '').trim().toLowerCase();
                if (!(rt === 'input' || rt === 'textarea' || rt === 'select' || ROLES[rr])) continue;
                if (only) { many = true; break; }
                only = r;
              }
              out.labelled = many ? null : only;
            }
            if (tag === 'input') {
              var p = e.parentElement;
              out.ancestorLabel = p && p.closest ? p.closest('label') : null;
              out.forLabel = null;
              if (id && id.trim()) {
                var ls = document.getElementsByTagName('label');
                for (var k = 0; k < ls.length; k++) if (ls[k].getAttribute('for') === id) { out.forLabel = ls[k]; break; }
              }
            }
            return out;
            """;

    /** {@link #bridgeLabelControl} decided from {@link #BRIDGE_FACTS_JS} (same rules as the element-by-element path). */
    private static org.openqa.selenium.WebElement bridgeFromFacts(org.openqa.selenium.WebElement element, String actionType, java.util.Map<?, ?> facts) {
        try {
            String tag = facts.get("tag") instanceof String t ? t : "";
            boolean isRead = actionType != null && (actionType.contains("Text") || actionType.contains("Read"));
            boolean isCheck = actionType != null && (actionType.equals("isElementSelected") || actionType.contains("Selected"));
            boolean isClick = isClickLikeAction(actionType);
            boolean isType = isTextInputAction(actionType);
            if ("label".equals(tag) && (isCheck || isClick || isType)) {
                if (facts.get("target") instanceof org.openqa.selenium.WebElement target) {
                    if (isCheck || isType) return target;
                    try {
                        String inType = facts.get("targetType") instanceof String s ? s : null;
                        boolean isRadioOrCheckbox = inType != null && ("radio".equalsIgnoreCase(inType) || "checkbox".equalsIgnoreCase(inType));
                        if (isRadioOrCheckbox) return (target.isDisplayed() || !element.isDisplayed()) ? target : element;
                        if (target.isDisplayed() && target.isEnabled()) return target;
                    } catch (Exception ignored) {}
                }
                return element;
            }
            if ((isType || isCheck) && !"input".equals(tag) && !"textarea".equals(tag) && !"select".equals(tag)
                    && facts.get("labelled") instanceof org.openqa.selenium.WebElement byRef) {
                return byRef;
            }
            if (isRead && "input".equals(tag)) {
                try {
                    if (facts.get("ancestorLabel") instanceof org.openqa.selenium.WebElement anc && anc.isDisplayed()) return anc;
                } catch (Exception ignored) {}
                try {
                    if (facts.get("forLabel") instanceof org.openqa.selenium.WebElement forLabel && forLabel.isDisplayed()) return forLabel;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return element;
    }

    /** The element-by-element bridge (drivers without page JavaScript, e.g. a native Appium context). */
    private static org.openqa.selenium.WebElement bridgeSequential(org.openqa.selenium.WebElement element, String actionType, org.openqa.selenium.WebDriver driver) {
        if (element == null) return null;
        try {
            String tag = element.getTagName().toLowerCase(java.util.Locale.ROOT);
            // a TEXT read only: an attribute or property read (getAttributeValue) stays on the control itself, never on its label
            boolean isRead = actionType != null && (actionType.contains("Text") || actionType.contains("Read"));
            boolean isCheck = actionType != null && (actionType.equals("isElementSelected") || actionType.contains("Selected"));
            boolean isClick = isClickLikeAction(actionType);
            boolean isType = isTextInputAction(actionType);

            // Label -> Control bridge (for CLICK, CHECK, TYPE)
            if ("label".equals(tag) && (isCheck || isClick || isType)) {
                java.util.List<org.openqa.selenium.WebElement> inputs = element.findElements(org.openqa.selenium.By.cssSelector("input, select, textarea"));
                org.openqa.selenium.WebElement target = !inputs.isEmpty() ? inputs.get(0) : null;
                if (target == null) {
                    String forId = element.getAttribute("for");
                    if (forId != null && !forId.isBlank()) {
                        try { target = driver.findElement(org.openqa.selenium.By.id(forId)); } catch (Exception ignored) {}
                    }
                }
                if (target != null) {
                    if (isCheck || isType) {
                        return target;
                    }
                    if (isClick) {
                        try {
                            String inType = target.getAttribute("type");
                            boolean isRadioOrCheckbox = inType != null &&
                                    ("radio".equalsIgnoreCase(inType) || "checkbox".equalsIgnoreCase(inType));
                            if (isRadioOrCheckbox) {
                                if (target.isDisplayed() || !element.isDisplayed()) {
                                    return target;
                                }
                                return element;
                            }
                            if (target.isDisplayed() && target.isEnabled()) {
                                return target;
                            }
                        } catch (Exception ignored) {}
                        return element;
                    }
                }
                return element;
            }

            // Label text -> control via aria-labelledby (TYPE / selection queries): the healed element names exactly one control
            if ((isType || isCheck) && !"input".equals(tag) && !"textarea".equals(tag) && !"select".equals(tag)) {
                org.openqa.selenium.WebElement byRef = labelledControl(element, driver);
                if (byRef != null) return byRef;
            }

            // Control -> Label bridge (for READ / getText when matched element is <input>)
            if (isRead && "input".equals(tag)) {
                try {
                    java.util.List<org.openqa.selenium.WebElement> ancestors = element.findElements(org.openqa.selenium.By.xpath("./ancestor::label[1]"));
                    if (!ancestors.isEmpty() && ancestors.get(0).isDisplayed()) {
                        return ancestors.get(0);
                    }
                } catch (Exception ignored) {}
                try {
                    String id = element.getAttribute("id");
                    if (id != null && !id.isBlank()) {
                        java.util.List<org.openqa.selenium.WebElement> forLabels = driver.findElements(org.openqa.selenium.By.cssSelector("label[for='" + id.replace("\\", "\\\\").replace("'", "\\'") + "']"));
                        if (!forLabels.isEmpty() && forLabels.get(0).isDisplayed()) {
                            return forLabels.get(0);
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return element;
    }

    private static final java.util.regex.Pattern SAFE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_:.\\-]{1,80}");
    private static final java.util.Set<String> LABELLED_ROLES = java.util.Set.of("textbox", "searchbox", "combobox", "checkbox", "radio", "switch", "listbox");

    /** The single form control whose {@code aria-labelledby} references this element's id, or null. */
    private static org.openqa.selenium.WebElement labelledControl(org.openqa.selenium.WebElement element, org.openqa.selenium.WebDriver driver) {
        try {
            String id = element.getAttribute("id");
            if (id == null || !SAFE_ID.matcher(id).matches()) return null;
            java.util.List<org.openqa.selenium.WebElement> refs = driver.findElements(org.openqa.selenium.By.cssSelector("[aria-labelledby~='" + id + "']"));
            org.openqa.selenium.WebElement only = null;
            for (org.openqa.selenium.WebElement r : refs) {
                String t = r.getTagName().toLowerCase(java.util.Locale.ROOT);
                String role = r.getAttribute("role");
                boolean control = "input".equals(t) || "textarea".equals(t) || "select".equals(t)
                        || (role != null && LABELLED_ROLES.contains(role.trim().toLowerCase(java.util.Locale.ROOT)));
                if (!control) continue;
                if (only != null) return null;   // ambiguous: keep the healed element
                only = r;
            }
            return only;
        } catch (Exception e) {
            return null;
        }
    }
}

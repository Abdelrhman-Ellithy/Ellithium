package Ellithium.core.ai.healing;

import Ellithium.core.ai.context.HealingContext;
import org.openqa.selenium.By;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a heal without a baseline knows about its target: the broken locator parsed into a structured intent (expected tag, attribute
 * words, text literals, ancestor-container words, positional-only flag) plus the call site's context recorded by the action layer
 * (action, kind of the typed value, option text, requested attribute, BDD step, page-object field and method).
 *
 * <p>Used only on the cold path. It supplies the cleaned bi-encoder query, the Tier-1 lexical tokens, a hard action / role filter and soft
 * preferences applied to candidates BEFORE the winner is picked, and an informativeness test: a positional or opaque locator with no usable
 * call-site context abstains instead of guessing.
 */
final class ColdIntent {

    /** Metadata keys written by the action layer into the healing context (same strings on both sides). */
    static final String CARRIER_KEY = "intent.carrier";
    /** Holder the orchestrator fills with the caller's frame path when a heal was found in a child frame (read by the action layer). */
    static final String FRAME_RETURN_KEY = "intent.frameReturn";
    static final String PAYLOAD_KIND = "intent.payloadKind";
    static final String OPTION_TEXT = "intent.optionText";
    static final String OPTION_VALUE = "intent.optionValue";
    static final String ATTRIBUTE = "intent.attribute";
    static final String BDD_STEP = "intent.bddStep";
    static final String FIELD = "intent.field";
    static final String CALLER = "intent.caller";

    /** Candidate score delta that removes a candidate the action cannot act on. */
    static final double INCOMPATIBLE = Double.NEGATIVE_INFINITY;

    /** Framework / naming boilerplate inside identity values (words() only ever sees literal values, never selector syntax). */
    private static final Set<String> NOISE = Set.of(
            "btn", "wrapper", "wrap", "container", "div", "span", "el", "elem", "element", "inner", "outer", "holder", "box", "col", "cls",
            "css", "xpath", "selector", "id", "name", "class", "data", "testid", "test", "cy", "qa", "js", "ng", "mat", "mdc", "mui", "comp",
            "component", "module", "the", "an", "and", "or", "to", "in", "on", "at", "for", "by", "is", "it", "of", "html", "body", "null",
            "none", "undefined");
    private static final Set<String> STEP_NOISE = Set.of(
            "given", "when", "then", "and", "but", "user", "users", "i", "we", "he", "she", "they", "the", "a", "an", "on", "in", "to", "into",
            "of", "for", "with", "should", "be", "is", "are", "see", "sees", "page", "clicks", "click", "enters", "enter", "types", "type",
            "selects", "select", "fills", "fill", "presses", "press", "opens", "open", "navigates", "navigate", "verifies", "verify", "checks",
            "check", "has", "have", "my", "his", "her", "their", "that", "this", "it", "button", "field", "link", "value", "text");
    private static final Set<String> METHOD_PREFIX = Set.of(
            "get", "set", "click", "enter", "type", "select", "fill", "verify", "assert", "is", "should", "check", "press", "open", "go",
            "navigate", "submit", "input", "find", "wait", "on", "do", "perform", "test", "when", "then", "given");
    /** Code and test vocabulary in method / variable names: says how the code is written, never what the target is. */
    private static final Set<String> CODE_WORDS = Set.of(
            "test", "tests", "verify", "check", "assert", "should", "find", "get", "click", "broken", "locator", "locators", "by", "elem",
            "element", "elements", "target", "current", "page", "case", "step", "steps", "spec", "suite", "scenario", "helper", "util",
            "utils", "action", "actions", "handle", "handler", "do", "run", "setup", "teardown", "my", "temp", "tmp", "var", "obj",
            "driver", "selenium", "e2e");
    /** Widget / structure words: they say what KIND of control the target is (used as a role preference), not what it says. */
    private static final Set<String> WIDGET_WORDS = Set.of(
            "tab", "bar", "item", "btn", "button", "submit", "link", "icon", "field", "input", "menu", "label", "wrapper", "container",
            "hook", "testid");
    /** Landmark words in a locator -> the landmark the harvester reports for an element inside that region. */
    private static final Map<String, String> LANDMARK_WORDS = Map.ofEntries(
            Map.entry("header", "banner"), Map.entry("masthead", "banner"), Map.entry("footer", "contentinfo"),
            Map.entry("nav", "navigation"), Map.entry("navigation", "navigation"), Map.entry("navbar", "navigation"),
            Map.entry("aside", "complementary"), Map.entry("sidebar", "complementary"), Map.entry("main", "main"));
    private static final Set<String> SEMANTIC_KEYS = Set.of(
            "id", "name", "data-testid", "data-test", "data-cy", "data-qa", "data-test-id", "aria-label", "placeholder", "title", "alt",
            "value", "for", "href", "label", "role", "data-id", "data-name", "data-action", "data-key", "data-field");
    private static final Set<String> POSITIONAL_PSEUDO = Set.of(
            "nth-child", "nth-of-type", "nth-last-child", "nth-last-of-type", "first-child", "last-child", "first-of-type", "last-of-type",
            "nth", "eq", "first", "last", "only-child", "only-of-type");
    private static final Set<String> CONTAINER_TAGS = Set.of(
            "form", "nav", "header", "footer", "aside", "main", "section", "article", "table", "dialog", "fieldset", "ul", "ol", "menu");
    private static final Set<String> TYPING_ACTIONS = Set.of("sendData", "clearElement", "setElementValueUsingJS");
    private static final Set<String> TYPED_INPUTS = Set.of(
            "email", "tel", "number", "date", "datetime-local", "month", "week", "time", "url", "password");
    private static final Set<String> TEXT_INPUT_EXCLUDED_TYPES = Set.of(
            "hidden", "submit", "button", "checkbox", "radio", "reset", "image", "file", "range", "color");
    private static final Set<String> INTERACTIVE_TAGS = Ellithium.core.ai.internal.ControlVocabulary.COLD_TARGET_TAGS;
    private static final Set<String> INTERACTIVE_ROLES = Ellithium.core.ai.internal.ControlVocabulary.COLD_TARGET_ROLES;

    /**
     * Widget roles of the shared accessibility module ({@code struct.axr}) that stand in for a missing explicit {@code role}: the implicit
     * role of a native control (input[type=image] button, summary button, area[href] link, range slider, number spinbutton, a grid's
     * td gridcell, contenteditable textbox, ...). Structural roles (row, cell, listitem, heading, landmarks) never do: they name page
     * structure, not the control a locator's widget word asks for.
     */
    private static final Set<String> AX_WIDGET_ROLES = Ellithium.core.ai.internal.ControlVocabulary.AX_WIDGET_ROLES;

    /** The computed widget role of a harvested candidate ({@code struct.axr}), or null when absent or structural. */
    static String widgetRole(Map<?, ?> struct) {
        if (struct == null || !(struct.get("axr") instanceof String r)) return null;
        String role = r.trim().toLowerCase(Locale.ROOT);
        return AX_WIDGET_ROLES.contains(role) ? role : null;
    }

    private static final Pattern BY_PARSE =Pattern.compile("^By\\.([a-zA-Z]+):\\s*(.*)$", Pattern.DOTALL);
    // Unicode-aware: letters of any script stay words (Arabic, CJK, accented text); camelCase and letter / digit boundaries split
    private static final Pattern WORD_SPLIT = Pattern.compile(
            "(?<=\\p{Ll})(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})|(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})|[^\\p{L}\\p{N}]+");
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("[^\\p{L}\\p{N}]+");
    // a raw identity token (digits kept) for the sibling comparison
    private static final Pattern RAW_SPLIT = Pattern.compile(
            "(?<=\\p{Ll})(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})|(?<=\\p{L})(?=\\p{N})|(?<=\\p{N})(?=\\p{L})|[^\\p{L}\\p{N}]+");
    // CSS-in-JS class names that are a hash only (styled-components, emotion, JSS, Svelte)
    private static final Pattern CSS_IN_JS = Pattern.compile("^(?:sc|css|jss|emotion|svelte)-[A-Za-z0-9_-]+$");
    private static final Pattern HEX_LIKE = Pattern.compile("^(?=[a-f]*\\d)[0-9a-f]{6,}$");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern WORD_THEN_DIGITS = Pattern.compile("(?i)[a-z]+\\d{1,2}");
    private static final Pattern DIGITS_THEN_WORD = Pattern.compile("\\d{1,2}[a-zA-Z]+");
    /** Gherkin outline placeholders (step structure, not data); quoted values, e-mails and numbers go through PIIBoundary.stripStepData. */
    private static final Pattern STEP_PLACEHOLDER = Pattern.compile("<[^>]*>");
    /** Longest locator text and BDD step parsed; longer input is cut so every pattern runs on bounded text. */
    private static final int MAX_LOCATOR_CHARS = 4_096, MAX_STEP_CHARS = 1_000;
    private static final Pattern QUOTED = Pattern.compile("'([^']*)'|\"([^\"]*)\"");
    // a quoted UI label: letters (any script), spaces, apostrophes, ampersands and hyphens only
    private static final Pattern UI_LABEL = Pattern.compile("\\p{L}[\\p{L} '&-]*");
    private static final int MAX_LABEL_WORDS = 4, MAX_LABEL_CHARS = 40;
    private static final Pattern QUOTE_EDGES = Pattern.compile("^['\"]|['\"]$");
    private static final Pattern TEST_CLASS = Pattern.compile(".*(Test|Tests|TestCase|IT|ITCase|Spec|Specs|Steps|StepDefinitions?|Stepdefs)$");
    private static final Pattern TEST_METHOD = Pattern.compile("^test[A-Z_0-9].*");
    // the position predicate of a parenthesised XPath group: (//a)[2] or (//div[@class='card'])[2]//button
    private static final Pattern GROUP_POSITION = Pattern.compile("^\\s*\\[\\s*(?:\\d+\\s*|last\\(\\)[^\\]]*|position\\(\\)[^\\]]*)\\]");
    // text compared with concat('It', "'", 's'): the literals are the text
    private static final Pattern XPATH_CONCAT = Pattern.compile(
            "(?:text\\(\\)|normalize-space\\(\\s*(?:text\\(\\)|\\.)?\\s*\\)|\\.)\\s*=\\s*concat\\s*\\(");
    private static final Pattern CSS_TAG = Pattern.compile("^([A-Za-z][\\w-]*|\\*)");
    // attribute name with CSS escapes ([xlink\:href='...']); the escapes are removed from the key
    private static final Pattern CSS_ATTR = Pattern.compile("^\\s*((?:[\\w:-]|\\\\.)+)\\s*(?:[~|^$*]?=\\s*(?:'([^']*)'|\"([^\"]*)\"|([^\\]\\s]+)))?");
    private static final Pattern XPATH_ATTR = Pattern.compile(
            "@([\\w:-]+)\\s*=\\s*(?:'([^']*)'|\"([^\"]*)\")|(?:contains|starts-with)\\s*\\(\\s*@([\\w:-]+)\\s*,\\s*(?:'([^']*)'|\"([^\"]*)\")\\s*\\)");
    private static final Pattern XPATH_TEXT = Pattern.compile(
            "(?:text\\(\\)|normalize-space\\(\\s*(?:text\\(\\)|\\.)?\\s*\\)|\\.)\\s*=\\s*(?:'([^']*)'|\"([^\"]*)\")"
                    + "|contains\\s*\\(\\s*(?:text\\(\\)|normalize-space\\(\\s*(?:text\\(\\)|\\.)?\\s*\\)|\\.)\\s*,\\s*(?:'([^']*)'|\"([^\"]*)\")\\s*\\)");
    // [^\]]* already takes trailing blanks: no second \s* before the bracket (that pair backtracks quadratically on an unclosed predicate)
    private static final Pattern XPATH_POSITION = Pattern.compile("\\[\\s*(?:\\d+\\s*|last\\(\\)[^\\]]*|position\\(\\)[^\\]]*)\\]");
    private static final Pattern XPATH_STEP_TAG = Pattern.compile("^(?:[\\w-]+::)?([A-Za-z*][\\w.-]*)");

    final String action;
    final Kind kind;
    final String tag;                                   // expected tag of the target, lower case, or null
    final Map<String, List<String>> attrWords;          // attribute key -> words of its value (target only)
    final List<String> textWords;                       // visible-text literals of the target
    final List<String> classWords;                      // words of the target's class names (weak evidence)
    final List<String> ancestorWords;                   // words of ancestor steps / compounds, plus container tags
    final boolean positional;                           // some step of the locator addresses by position / layout
    private final boolean targetPositional;             // the target step itself does
    final String payloadKind, optionText, optionValue, attribute, bddStep, field, caller;
    private final List<String> identityTokens;          // raw identity tokens of the target (digits kept)

    enum Kind { ID, NAME, CLASS, CSS, XPATH, LINK_TEXT, PARTIAL_LINK_TEXT, TAG, OTHER }

    private ColdIntent(String action, Kind kind, String tag, Map<String, List<String>> attrWords, List<String> textWords,
                       List<String> classWords, List<String> ancestorWords, boolean positional, boolean targetPositional,
                       List<String> identityTokens, Map<String, Object> meta) {
        this.action = action == null ? "" : action;
        this.kind = kind;
        this.tag = tag;
        this.attrWords = attrWords;
        this.textWords = textWords;
        this.classWords = classWords;
        this.ancestorWords = ancestorWords;
        this.positional = positional || targetPositional;
        this.targetPositional = targetPositional;
        this.identityTokens = identityTokens;
        this.payloadKind = str(meta, PAYLOAD_KIND);
        this.optionText = str(meta, OPTION_TEXT);
        this.optionValue = str(meta, OPTION_VALUE);
        this.attribute = str(meta, ATTRIBUTE);
        String step = str(meta, BDD_STEP);
        this.bddStep = step != null && step.length() > MAX_STEP_CHARS ? step.substring(0, MAX_STEP_CHARS) : step;
        this.field = str(meta, FIELD);
        this.caller = str(meta, CALLER);
    }

    /**
     * Adds what the cold path needs to the healing context: ONE field name for the call site (the declared {@code By} field found by
     * the source-location resolver, else the action layer's value) and the caller method.
     */
    static HealingContext enrich(HealingContext ctx, Ellithium.core.ai.models.HealingRequest request) {
        Map<String, Object> meta = new LinkedHashMap<>(ctx.metadata());
        String field = null;
        boolean testCode = false;
        try {
            HealingContextBuilder.SourceLocation loc = HealingContextBuilder.resolveSourceLocation(request.stackTrace());
            if (loc != null) {
                field = loc.fieldName;
                testCode = isTestCode(loc.className, loc.methodName);
            }
        } catch (RuntimeException ignored) { }
        if (field == null || field.isBlank()) field = request.fieldName();
        if (field != null && !field.isBlank()) meta.put(FIELD, field);
        if (testCode) {
            meta.remove(CALLER);      // a test method names a scenario, not the element
        } else if (request.callerMethod() != null && !request.callerMethod().isBlank() && !"unknown".equals(request.callerMethod())) {
            meta.putIfAbsent(CALLER, request.callerMethod());
        }
        return new HealingContext(ctx.testIdentifier(), ctx.testName(), ctx.brokenLocator(), ctx.actionType(), ctx.deadlineMillis(), meta);
    }

    /** The intent of the heal in progress (call-site metadata from the current healing context). */
    static ColdIntent of(By locator, String actionType) {
        Map<String, Object> meta = HealingContext.currentOptional().map(HealingContext::metadata).orElse(Map.of());
        return parse(locator, actionType, meta);
    }

    static ColdIntent parse(By locator, String actionType, Map<String, Object> meta) {
        Map<String, Object> m = meta == null ? Map.of() : meta;
        String raw = locator == null ? "" : locator.toString();
        // a locator longer than any hand-written one is cut: every pattern below then runs on bounded input
        if (raw.length() > MAX_LOCATOR_CHARS) raw = raw.substring(0, MAX_LOCATOR_CHARS);
        Matcher bm = BY_PARSE.matcher(raw.trim());
        String method = bm.find() ? bm.group(1) : "";
        String value = method.isEmpty() ? raw : bm.group(2).trim();
        Map<String, List<String>> attrs = new LinkedHashMap<>();
        List<String> text = new ArrayList<>(), classes = new ArrayList<>(), ancestors = new ArrayList<>();
        String tag = null;
        List<String> identity = new ArrayList<>();
        boolean positional = false, anyPositional = false;
        Kind kind;
        switch (method) {
            case "id" -> { kind = Kind.ID; put(attrs, "id", value); identity.addAll(rawTokens(value)); }
            case "name" -> { kind = Kind.NAME; put(attrs, "name", value); identity.addAll(rawTokens(value)); }
            case "className" -> { kind = Kind.CLASS; classes.addAll(words(value)); identity.addAll(rawTokens(value)); }
            case "linkText" -> { kind = Kind.LINK_TEXT; tag = "a"; text.addAll(words(value)); identity.addAll(rawTokens(value)); }
            case "partialLinkText" -> { kind = Kind.PARTIAL_LINK_TEXT; tag = "a"; text.addAll(words(value)); identity.addAll(rawTokens(value)); }
            case "tagName" -> { kind = Kind.TAG; tag = value.toLowerCase(Locale.ROOT); positional = true; }
            case "cssSelector" -> {
                kind = Kind.CSS;
                List<String> compounds = splitCss(value);
                for (int i = 0; i < compounds.size(); i++) {
                    boolean target = i == compounds.size() - 1;
                    CssCompound c = parseCompound(compounds.get(i));
                    if (target) {
                        tag = c.tag;
                        identity.addAll(c.rawIdentity);
                        attrs.putAll(c.attrs);
                        text.addAll(c.text);
                        classes.addAll(c.classes);
                        positional = c.positional || (c.attrs.isEmpty() && c.text.isEmpty() && c.classes.isEmpty());
                    } else {
                        anyPositional |= c.positional;
                        for (List<String> w : c.attrs.values()) ancestors.addAll(w);
                        ancestors.addAll(c.classes);
                        ancestors.addAll(c.text);
                        if (c.tag != null && CONTAINER_TAGS.contains(c.tag)) ancestors.add(c.tag);
                    }
                }
            }
            case "xpath" -> {
                kind = Kind.XPATH;
                String v = value;
                if (v.startsWith("(")) {
                    int close = closing(v, 0, '(', ')');
                    Matcher gp = close > 0 ? GROUP_POSITION.matcher(v.substring(close + 1)) : null;
                    if (gp != null && gp.find()) {
                        String rest = v.substring(close + 1 + gp.end());
                        // (//a)[2] addresses the target by position; (//div[...])[2]//button only its container
                        if (rest.isBlank()) positional = true; else anyPositional = true;
                        v = v.substring(1, close) + rest;
                    }
                }
                List<String> steps = splitXpath(v);
                for (int i = 0; i < steps.size(); i++) {
                    boolean target = i == steps.size() - 1;
                    String step = stripNegations(steps.get(i));
                    Map<String, List<String>> sa = new LinkedHashMap<>();
                    List<String> st = new ArrayList<>();
                    Matcher am = XPATH_ATTR.matcher(step);
                    while (am.find()) {
                        String key = am.group(1) != null ? am.group(1) : am.group(4);
                        String val = am.group(2) != null ? am.group(2) : am.group(3) != null ? am.group(3) : am.group(5) != null ? am.group(5) : am.group(6);
                        if ("class".equalsIgnoreCase(key)) (target ? classes : ancestors).addAll(words(val));
                        else if ("style".equalsIgnoreCase(key)) { if (target) positional = true; }
                        else put(sa, key.toLowerCase(Locale.ROOT), val);
                        if (target && !"style".equalsIgnoreCase(key)) identity.addAll(rawTokens(val));
                    }
                    Matcher tm = XPATH_TEXT.matcher(step);
                    while (tm.find()) {
                        for (int g = 1; g <= 4; g++) if (tm.group(g) != null) {
                            st.addAll(words(tm.group(g)));
                            if (target) identity.addAll(rawTokens(tm.group(g)));
                            break;
                        }
                    }
                    Matcher cm = XPATH_CONCAT.matcher(step);
                    while (cm.find()) {
                        int close = closing(step, cm.end() - 1, '(', ')');
                        if (close < 0) break;
                        StringBuilder lit = new StringBuilder();
                        Matcher q = QUOTED.matcher(step.substring(cm.end(), close));
                        while (q.find()) lit.append(q.group(1) != null ? q.group(1) : q.group(2));
                        st.addAll(words(lit.toString()));
                        if (target) identity.addAll(rawTokens(lit.toString()));
                    }
                    Matcher stm = XPATH_STEP_TAG.matcher(step);
                    String stepTag = stm.find() ? stm.group(1).toLowerCase(Locale.ROOT) : null;
                    if ("*".equals(stepTag) || "node".equals(stepTag)) stepTag = null;
                    if (target) {
                        tag = stepTag;
                        attrs.putAll(sa);
                        text.addAll(st);
                        if (XPATH_POSITION.matcher(step).find()) positional = true;
                        if (sa.isEmpty() && st.isEmpty() && classes.isEmpty()) positional = true;
                    } else {
                        if (XPATH_POSITION.matcher(step).find()) anyPositional = true;
                        for (List<String> w : sa.values()) ancestors.addAll(w);
                        ancestors.addAll(st);
                        if (stepTag != null && CONTAINER_TAGS.contains(stepTag)) ancestors.add(stepTag);
                    }
                }
            }
            default -> { kind = Kind.OTHER; put(attrs, "value", value); }
        }
        return new ColdIntent(actionType, kind, tag, attrs, dedupe(text), dedupe(classes), dedupe(ancestors), anyPositional, positional,
                dedupe(identity), m);
    }

    // ───────────────────────── informativeness ─────────────────────────

    /** Evidence the locator itself carries about its target: 0 (positional / opaque) to 1 (several meaningful words). */
    double locatorInformativeness() {
        double w = 0;
        Set<String> seen = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> e : attrWords.entrySet()) {
            double weight = SEMANTIC_KEYS.contains(e.getKey()) || e.getKey().startsWith("data-") || e.getKey().startsWith("aria-") ? 1.0 : 0.6;
            for (String t : e.getValue()) if (seen.add(t)) w += weight;
        }
        for (String t : textWords) if (seen.add(t)) w += 1.0;
        for (String t : classWords) if (seen.add(t)) w += 0.4;
        double info = Math.min(1.0, w / 2.0);
        return targetPositional ? info * 0.5 : info;
    }

    /** Evidence the call site carries (page-object field / method name, BDD step, dropdown option). */
    double contextInformativeness() {
        if (optionText != null || optionValue != null) return 1.0;
        // a typed value of a specific kind (an e-mail address, a phone number, a date, a URL, a number) tells which field it belongs in
        if (payloadKind != null && !"text".equals(payloadKind)) return 0.5;
        int names = callerWords().size() + fieldWords().size();
        int step = stepWords().size();
        return Math.min(1.0, (names >= 1 ? 0.5 : 0.0) + (step >= 2 ? 0.5 : step == 1 ? 0.25 : 0.0));
    }

    /** True when the heal has enough to go on; otherwise the cold path abstains rather than guess. */
    boolean informative() {
        return locatorInformativeness() >= INFORMATIVE_LOCATOR || contextInformativeness() >= 0.5;
    }

    /** Locator informativeness needed when the call site adds no context (fitted with the cold gate on cold training data). */
    static final double INFORMATIVE_LOCATOR = 0.6;

    // ───────────────────────── query / lexical tokens ─────────────────────────

    /** Target words in locator order (attribute words, then text, then class words). */
    List<String> targetWords() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (List<String> w : attrWords.values()) out.addAll(w);
        out.addAll(textWords);
        out.addAll(classWords);
        return new ArrayList<>(out);
    }

    /**
     * Clean text for the bi-encoder query on the cold path: the target's core words (no widget words), the container words, and - only
     * when the locator names nothing - the page-object field / method and the BDD step words. No CSS / XPath syntax, no framework noise.
     */
    String queryText() {
        LinkedHashSet<String> out = new LinkedHashSet<>(coreWords());
        out.addAll(ancestorWords);
        // call-site names only stand in for a locator that names nothing: a single meaningful word ("Services") is never diluted
        if (targetWords().isEmpty()) {
            out.addAll(fieldWords());
            out.addAll(callerWords());
            out.addAll(stepWords());
        }
        return String.join(" ", out);
    }

    /** Target words without widget / structure words (the words the visible text can say); all target words when only widget words. */
    List<String> coreWords() {
        List<String> all = targetWords(), core = new ArrayList<>();
        for (String w : all) if (!WIDGET_WORDS.contains(w)) core.add(w);
        return core.isEmpty() ? all : core;
    }

    /** Widget / structure words of the target (button, btn, link, tab, menu, ...), read from the raw identity tokens. */
    List<String> widgetWords() {
        List<String> out = new ArrayList<>();
        for (String w : identityTokens) if (WIDGET_WORDS.contains(w) && !out.contains(w)) out.add(w);
        return out;
    }

    /**
     * The text embedded for the cold query: the recorded query plus runtime words that are never recorded (telemetry, logs, toString):
     * the dropdown option words and the short quoted UI labels of the BDD step ({@link #quotedStepLabels}).
     */
    String embeddingText(String query) {
        List<String> w = new ArrayList<>();
        if (optionText != null) w.addAll(words(optionText));
        for (String t : quotedStepLabels()) if (!w.contains(t)) w.add(t);
        return w.isEmpty() ? query : query + " " + String.join(" ", w);
    }

    /**
     * Words of the short quoted UI labels in the BDD step ({@code When user clicks "Shopping bag"}), only for a locator that names
     * nothing and an action that types nothing (click, hover, select, selection query): there a quoted value names a control, while on a
     * typing action it is user data. A label is at most four words of letters (no digit, '@', URL or placeholder) and is used for the
     * in-memory embedding only.
     */
    List<String> quotedStepLabels() {
        if (bddStep == null || !targetWords().isEmpty() || !labelAction(action)) return List.of();
        List<String> out = new ArrayList<>();
        Matcher q = QUOTED.matcher(bddStep);
        while (q.find()) {
            String label = (q.group(1) != null ? q.group(1) : q.group(2)).trim();
            if (label.isEmpty() || label.length() > MAX_LABEL_CHARS || !UI_LABEL.matcher(label).matches()) continue;
            if (WHITESPACE.split(label).length > MAX_LABEL_WORDS) continue;
            for (String t : words(label)) if (!out.contains(t)) out.add(t);
        }
        return out;
    }

    private static boolean labelAction(String action) {
        String a = action.toLowerCase(Locale.ROOT);
        return a.contains("click") || a.contains("hover") || a.startsWith("select") || a.startsWith("deselect") || "iselementselected".equals(a);
    }

    /** Tokens for the Tier-1 lexical match: target, container, field and method words (and step words when the rest is sparse). */
    Set<String> lexicalTokens() {
        LinkedHashSet<String> out = new LinkedHashSet<>(targetWords());
        out.addAll(ancestorWords);
        if (targetWords().isEmpty()) {
            out.addAll(fieldWords());
            out.addAll(callerWords());
            if (out.size() < 2) out.addAll(stepWords());
        }
        return out;
    }

    List<String> fieldWords() { return nameWords(field); }

    List<String> callerWords() { return nameWords(caller); }

    List<String> stepWords() {
        List<String> out = new ArrayList<>();
        if (bddStep == null) return out;
        // Gherkin parameters (quoted values, <placeholders>), e-mail addresses and numbers are test data, possibly personal: dropped
        String structural = Ellithium.core.ai.security.PIIBoundary.stripStepData(STEP_PLACEHOLDER.matcher(bddStep).replaceAll(" "));
        for (String t : words(structural)) if (!STEP_NOISE.contains(t)) out.add(t);
        return dedupe(out);
    }

    private static List<String> nameWords(String name) {
        List<String> w = words(name);
        if (!w.isEmpty() && METHOD_PREFIX.contains(w.get(0))) w = w.subList(1, w.size());
        List<String> out = new ArrayList<>();
        for (String t : w) if (!METHOD_PREFIX.contains(t) && !CODE_WORDS.contains(t)) out.add(t);
        return out;
    }

    /** A test class or test method: its name describes a scenario, not the element (never used as call-site context). */
    static boolean isTestCode(String className, String methodName) {
        String simple = className == null ? "" : className.substring(className.lastIndexOf('.') + 1);
        int inner = simple.indexOf('$');
        if (inner >= 0) simple = simple.substring(0, inner);
        boolean testClass = TEST_CLASS.matcher(simple).matches();
        boolean testMethod = methodName != null && TEST_METHOD.matcher(methodName).matches();
        return testClass || testMethod;
    }

    // ───────────────────────── sibling-swap guard ─────────────────────────

    /** Role / control words: a rename that only swaps these (textarea-field -> textarea-input) keeps the target's identity. */
    private static final Set<String> ROLE_WORDS = Set.of(
            "field", "input", "inp", "txt", "text", "textbox", "box", "area", "btn", "button", "link", "lnk", "label", "lbl", "title",
            "heading", "el", "elem", "element", "control", "ctrl", "wrapper", "wrap", "container", "icon", "img", "image", "dropdown",
            "dd", "select", "picker", "item", "entry", "value", "val", "fld");
    /** Strong qualifiers: losing or gaining one means a different field of the same kind (billing vs shipping, confirm-, old / new). */
    private static final Set<String> QUALIFIERS = Set.of(
            "billing", "shipping", "old", "new", "current", "previous", "prev", "next", "min", "max", "minimum", "maximum", "start", "end",
            "begin", "first", "last", "primary", "secondary", "confirm", "confirmation", "repeat", "retype", "verify", "login", "logout",
            "signin", "signout", "signup", "home", "work", "mobile", "personal", "business", "alternate", "source", "target", "src", "dest",
            "destination", "sender", "recipient", "buyer", "seller", "public", "private", "local", "remote");
    /**
     * Weak qualifiers: ordinary words inside identities ("sign-up", "go-to-cart"); they mark a sibling only when swapped for their partner
     * (from -> to, on -> off, top -> bottom, day -> month).
     */
    private static final Map<String, Set<String>> WEAK_PARTNERS = Map.ofEntries(
            Map.entry("from", Set.of("to")), Map.entry("to", Set.of("from")), Map.entry("on", Set.of("off")), Map.entry("off", Set.of("on")),
            Map.entry("up", Set.of("down")), Map.entry("down", Set.of("up")), Map.entry("yes", Set.of("no")), Map.entry("no", Set.of("yes")),
            Map.entry("top", Set.of("bottom")), Map.entry("bottom", Set.of("top")), Map.entry("left", Set.of("right")),
            Map.entry("right", Set.of("left")), Map.entry("upper", Set.of("lower")), Map.entry("lower", Set.of("upper")),
            Map.entry("inner", Set.of("outer")), Map.entry("outer", Set.of("inner")), Map.entry("open", Set.of("close")),
            Map.entry("close", Set.of("open")), Map.entry("show", Set.of("hide")), Map.entry("hide", Set.of("show")),
            Map.entry("add", Set.of("remove", "delete")), Map.entry("remove", Set.of("add")), Map.entry("delete", Set.of("add")),
            Map.entry("enable", Set.of("disable")), Map.entry("disable", Set.of("enable")), Map.entry("accept", Set.of("reject", "cancel")),
            Map.entry("reject", Set.of("accept")), Map.entry("approve", Set.of("deny")), Map.entry("deny", Set.of("approve")),
            Map.entry("increase", Set.of("decrease")), Map.entry("decrease", Set.of("increase")), Map.entry("before", Set.of("after")),
            Map.entry("after", Set.of("before")), Map.entry("parent", Set.of("child")), Map.entry("child", Set.of("parent")),
            Map.entry("save", Set.of("cancel")), Map.entry("cancel", Set.of("save", "accept", "submit", "confirm")),
            Map.entry("submit", Set.of("cancel", "reset")), Map.entry("reset", Set.of("submit")), Map.entry("edit", Set.of("delete")),
            Map.entry("day", Set.of("month", "year")), Map.entry("month", Set.of("day", "year")), Map.entry("year", Set.of("day", "month")));

    private static List<String> rawTokens(String v) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String piece : WHITESPACE.split(normalize(v).trim())) {
            for (String t : RAW_SPLIT.split(stripGenerated(piece))) if (!t.isEmpty()) out.add(t.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /**
     * True when the candidate looks like a SIBLING of the missing target rather than the target renamed: compared with the candidate's
     * identity value that best matches the broken locator, a qualifier was lost or gained (billing -> shipping, old -> new, confirm-),
     * a number changed (line1 -> line2), or a content word was replaced by another content word. Swaps of role words only
     * (textarea-field -> textarea-input) and dropping a non-qualifier word (main-page-title -> page-title) are renames.
     */
    boolean siblingSwap(Map<String, Object> attrs) {
        if (attrs == null || identityTokens.isEmpty()) return false;
        Set<String> old = new LinkedHashSet<>(identityTokens);
        List<String> values = new ArrayList<>();
        for (String k : new String[]{"id", "name", "data-testid", "data-test", "data-cy", "data-qa", "data-id", "aria-label", "placeholder",
                "title", "label", "text"}) {
            String v = str(attrs, k);
            if (v != null && v.length() <= 120) values.add(v);
        }
        String cls = str(attrs, "class");
        if (cls != null) values.addAll(List.of(WHITESPACE.split(cls.trim())));
        Set<String> best = null;
        int bestHit = 0;
        for (String v : values) {
            Set<String> c = new LinkedHashSet<>(rawTokens(v));
            int hit = 0;
            for (String t : c) if (old.contains(t)) hit++;
            if (hit > bestHit || (hit == bestHit && hit > 0 && best != null && c.size() < best.size())) { best = c; bestHit = hit; }
        }
        if (best == null) return false;
        // the same words joined or split (user-name / username / userName) are one identity, never a sibling
        if (String.join("", identityTokens).equals(String.join("", best))) return false;
        Set<String> missing = new LinkedHashSet<>(old), extra = new LinkedHashSet<>(best);
        missing.removeAll(best);
        extra.removeAll(old);
        // an abbreviation and its full word (addr / address, prev / previous) are one word; three letters are too short to tell
        // (sub / submit), and a qualifier never merges with an ordinary word (new / newsletter stays a difference)
        for (java.util.Iterator<String> it = missing.iterator(); it.hasNext(); ) {
            String m = it.next();
            for (String e : extra) {
                boolean prefix = Math.min(m.length(), e.length()) >= 4 && (m.startsWith(e) || e.startsWith(m));
                if (prefix && QUALIFIERS.contains(m) == QUALIFIERS.contains(e)) { it.remove(); extra.remove(e); break; }
            }
        }
        for (String t : missing) if (QUALIFIERS.contains(t) || t.chars().allMatch(Character::isDigit)) return true;
        for (String t : extra) if (QUALIFIERS.contains(t) || t.chars().allMatch(Character::isDigit)) return true;
        for (String t : missing) {
            Set<String> partners = WEAK_PARTNERS.get(t);
            if (partners != null) for (String p : partners) if (extra.contains(p)) return true;
        }
        boolean lostContent = missing.stream().anyMatch(t -> !ROLE_WORDS.contains(t));
        boolean gainedContent = extra.stream().anyMatch(t -> !ROLE_WORDS.contains(t));
        return lostContent && gainedContent;
    }

    /** Typing action whose first-ranked candidate is disabled: the heal abstains rather than move the text to an enabled sibling. */
    boolean typingBlocked(Map<String, Object> attrs) {
        if (attrs == null || !TYPING_ACTIONS.contains(action)) return false;
        return attrs.get("struct") instanceof Map<?, ?> st && st.get("dis") != null;
    }

    // ───────────────────────── candidate compatibility ─────────────────────────

    /** Whether a heal for this action must land on a displayed element (presence waits and attribute reads may target hidden ones). */
    boolean needsVisibleTarget() {
        return !(action.startsWith("waitFor") || "getAttributeValue".equals(action));
    }

    /** Whether the action can act on a live element (one attribute fetch); unknown attributes never block. */
    boolean compatibleLive(org.openqa.selenium.WebDriver driver, org.openqa.selenium.WebElement el) {
        try {
            List<Map<String, Object>> attrs = Ellithium.core.ai.dom.CandidateAttributeBatcher.fetch(driver, List.of(el));
            if (attrs == null || attrs.isEmpty() || attrs.get(0) == null) return true;
            return !Double.isInfinite(adjustment(attrs.get(0)));
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Score delta for one harvested candidate: {@link #INCOMPATIBLE} when the action cannot act on it (typing into a non-editable element,
     * a dropdown action on a non-select, a selection query on a non-selectable element, reading href from an element without one), else
     * a small soft preference (option text present, value-kind fit, interactive target for clicks, expected tag, container match).
     */
    double adjustment(Map<String, Object> attrs) {
        if (attrs == null) return 0.0;
        String t = lower(attrs.get("tag")), type = lower(attrs.get("type")), role = lower(attrs.get("role"));
        Map<?, ?> st = attrs.get("struct") instanceof Map<?, ?> m ? m : Map.of();
        // the explicit role decides; without one the computed widget role of the shared accessibility module stands in (editability
        // keeps the explicit role only: a native select's implicit combobox never takes typed text)
        String axRole = role != null && !role.isBlank() ? role : widgetRole(st);
        boolean readOnly = st.get("ro") != null, disabled = st.get("dis") != null;
        double d = 0.0;
        switch (action) {
            case "sendData", "clearElement", "setElementValueUsingJS" -> {
                // a disabled field is NOT removed here: if it ranks first, the heal abstains (typingBlocked) instead of moving to a sibling
                if (!(editable(t, type, role, attrs) || st.get("ce") != null) || readOnly) return INCOMPATIBLE;   // ce: inside an editor
                d += payloadFit(t, type, attrs);
            }
            case "uploadFile", "uploadMultipleFiles", "uploadFileUsingJS" -> {
                if (!("input".equals(t) && "file".equals(type))) return INCOMPATIBLE;
            }
            case "selectDropdownByText", "selectDropdownByValue", "selectDropdownByIndex", "deselectAll", "deselectDropdownByText",
                 "deselectDropdownByValue", "deselectDropdownByIndex", "selectDropdownByTextForMultipleElements" -> {
                // a native select, or a styled wrapper that holds exactly one (the orchestrator bridges to it)
                if (!"select".equals(t) && !(st.get("isel") instanceof Number n && n.intValue() == 1)) return INCOMPATIBLE;
                d += optionFit(st);
            }
            case "isElementSelected" -> {
                if (!selectable(t, type, role) && !"label".equals(t)) return INCOMPATIBLE;   // a label is resolved to its control
            }
            case "isElementEnabled" -> {
                if (!((t != null && INTERACTIVE_TAGS.contains(t)) || "fieldset".equals(t) || (axRole != null && INTERACTIVE_ROLES.contains(axRole)))) {
                    return INCOMPATIBLE;
                }
            }
            case "getAttributeValue" -> {
                if ("href".equalsIgnoreCase(attribute) && blank(attrs.get("href"))) return INCOMPATIBLE;
            }
            case "clickOnElement", "doubleClick", "rightClick", "hoverOverElement", "javascriptClick" -> {
                if (!interactive(t, axRole, attrs)) d -= 0.08;
            }
            default -> { }
        }
        d += WIDGET_WEIGHT * widgetFit(t, type, axRole) + LANDMARK_WEIGHT * landmarkFit(attrs);
        if (tag != null && t != null) {
            if (tag.equals(t)) d += 0.03;
            else if (!compatibleTags(tag, t, type, axRole)) d -= 0.05;
        }
        if (!ancestorWords.isEmpty()) {
            Set<String> ctx = new LinkedHashSet<>();
            for (String k : new String[]{"form-id", "landmark", "ancestor-label", "nearest-heading"}) ctx.addAll(words(str(attrs, k)));
            for (String w : ancestorWords) if (ctx.contains(w)) { d += 0.04; break; }
        }
        return d;
    }

    /**
     * Weights of the bounded cold signals below, selected by the constrained fit on cold training data. A visible-text alignment bonus
     * was measured and removed: it rewarded look-alikes that show the same words when the target itself is gone.
     */
    static final double WIDGET_WEIGHT = 0.04, LANDMARK_WEIGHT = 0.05;

    /** 1 when the candidate is the kind of control the locator's widget words name (button, link, tab, menu, input, icon, label). */
    double widgetFit(String t, String type, String role) {
        List<String> ww = widgetWords();
        if (ww.isEmpty() || t == null) return 0.0;
        String r = role == null ? "" : role;
        for (String w : ww) {
            boolean fit = switch (w) {
                case "button", "btn", "submit" -> "button".equals(t) || "button".equals(r)
                        || ("input".equals(t) && ("submit".equals(type) || "button".equals(type)));
                case "link" -> "a".equals(t) || "link".equals(r);
                case "tab" -> "tab".equals(r);
                case "menu" -> r.startsWith("menu") || "nav".equals(t);
                case "input", "field" -> "input".equals(t) || "textarea".equals(t) || "select".equals(t) || "textbox".equals(r);
                case "icon" -> "svg".equals(t) || "i".equals(t) || "img".equals(t);
                case "label" -> "label".equals(t);
                default -> false;
            };
            if (fit) return 1.0;
        }
        return 0.0;
    }

    /**
     * Landmark the locator names (header, footer, nav, aside, main) against the candidate's landmark: +1 inside it, -1 in the opposite
     * page region (header vs footer), 0 otherwise or when the locator names no landmark.
     */
    double landmarkFit(Map<String, Object> attrs) {
        Set<String> want = new LinkedHashSet<>();
        for (String w : targetWords()) if (LANDMARK_WORDS.containsKey(w)) want.add(LANDMARK_WORDS.get(w));
        for (String w : ancestorWords) if (LANDMARK_WORDS.containsKey(w)) want.add(LANDMARK_WORDS.get(w));
        if (want.isEmpty() || attrs == null) return 0.0;
        String lm = lower(attrs.get("landmark"));
        if (lm == null || lm.isEmpty()) return 0.0;
        if (want.contains(lm)) return 1.0;
        // only the opposite page region of a region the locator names (and does not also name) counts against the candidate;
        // the harvester reports the NEAREST landmark, so an element in a nav inside the header reads "navigation", never opposite
        boolean opposite = (want.contains("banner") && "contentinfo".equals(lm)) || (want.contains("contentinfo") && "banner".equals(lm));
        return opposite ? -1.0 : 0.0;
    }

    private double optionFit(Map<?, ?> st) {
        if (optionText == null && optionValue == null) return 0.0;
        String key = optionText != null ? "opts" : "optv";
        String want = norm(optionText != null ? optionText : optionValue);
        Object opts = st.get(key);
        if (!(opts instanceof String s) || s.isEmpty()) return 0.0;      // options not known: no evidence either way
        for (String o : s.split("\n")) if (norm(o).equals(want)) return 0.5;
        return -0.3;
    }

    /** Kind of the typed value: from the value itself, or "password" when the locator / field / method names one (a value cannot tell). */
    String effectivePayloadKind() {
        if (payloadKind == null) return null;
        Set<String> names = new LinkedHashSet<>(targetWords());
        names.addAll(fieldWords());
        names.addAll(callerWords());
        for (String w : names) if (w.equals("password") || w.equals("passwd") || w.equals("pwd") || w.equals("passcode")) return "password";
        return payloadKind;
    }

    private double payloadFit(String t, String type, Map<String, Object> attrs) {
        String kind = effectivePayloadKind();
        if (kind == null || "text".equals(kind)) return 0.0;
        Set<String> w = new LinkedHashSet<>();
        for (String k : new String[]{"id", "name", "placeholder", "aria-label", "label", "title"}) w.addAll(words(str(attrs, k)));
        Set<String> fitTypes, hintWords;
        switch (kind) {
            case "password" -> { fitTypes = Set.of("password"); hintWords = Set.of("password", "passwd", "pwd", "passcode"); }
            case "email" -> { fitTypes = Set.of("email"); hintWords = Set.of("email", "mail"); }
            case "phone", "number" -> {
                // a digits-only value may be a phone number, a quantity, a ZIP code or an OTP: tel and number both fit
                fitTypes = Set.of("tel", "number");
                hintWords = Set.of("phone", "mobile", "tel", "telephone", "cell", "number", "qty", "quantity", "amount", "count", "age", "zip",
                        "postal", "price", "otp", "code", "pin");
            }
            case "date" -> { fitTypes = Set.of("date", "datetime-local", "month", "week"); hintWords = Set.of("date", "dob", "birth", "day"); }
            case "url" -> { fitTypes = Set.of("url"); hintWords = Set.of("url", "website", "site", "link", "homepage"); }
            default -> { return 0.0; }
        }
        if (type != null && fitTypes.contains(type)) return 0.08;
        for (String h : hintWords) if (w.contains(h)) return 0.06;
        // only a field typed for a clearly different kind of value is penalised; type=text (ZIP, OTP, text date pickers) never is
        if (type != null && TYPED_INPUTS.contains(type)) return -0.10;
        return 0.0;
    }

    private static boolean editable(String t, String type, String role, Map<String, Object> attrs) {
        if ("textarea".equals(t)) return true;
        if ("input".equals(t)) return type == null || "file".equals(type) || !TEXT_INPUT_EXCLUDED_TYPES.contains(type);
        String ce = lower(attrs.get("contenteditable"));
        if ("true".equals(ce) || "".equals(ce) || "plaintext-only".equals(ce)) return true;
        return "textbox".equals(role) || "searchbox".equals(role) || "combobox".equals(role);
    }

    /** Native controls only: Selenium's isSelected() reports state for option, checkbox and radio, and is always false elsewhere. */
    private static boolean selectable(String t, String type, String role) {
        if ("option".equals(t)) return true;
        return "input".equals(t) && ("checkbox".equals(type) || "radio".equals(type));
    }

    private static boolean interactive(String t, String role, Map<String, Object> attrs) {
        if (t != null && (INTERACTIVE_TAGS.contains(t) || t.contains("-"))) return true;
        if (role != null && INTERACTIVE_ROLES.contains(role)) return true;
        if (!blank(attrs.get("onclick"))) return true;
        Object tab = attrs.get("tabindex");
        return tab != null && !"-1".equals(String.valueOf(tab).trim());
    }

    private static boolean compatibleTags(String expected, String t, String type, String role) {
        if ("button".equals(expected)) return "button".equals(role) || ("input".equals(t) && type != null && Set.of("submit", "button", "reset").contains(type)) || "a".equals(t);
        if ("a".equals(expected)) return "link".equals(role) || "button".equals(t);
        if ("input".equals(expected)) return "textarea".equals(t) || "select".equals(t) || "textbox".equals(role);
        return false;
    }

    // ───────────────────────── parsing helpers ─────────────────────────

    private record CssCompound(String tag, Map<String, List<String>> attrs, List<String> text, List<String> classes, boolean positional,
                               List<String> rawIdentity) {}

    private static CssCompound parseCompound(String c) {
        Map<String, List<String>> attrs = new LinkedHashMap<>();
        List<String> text = new ArrayList<>(), classes = new ArrayList<>(), raw = new ArrayList<>();
        String tag = null;
        boolean positional = false;
        int i = 0, n = c.length();
        Matcher tm = CSS_TAG.matcher(c);
        if (tm.find()) { if (!"*".equals(tm.group(1))) tag = tm.group(1).toLowerCase(Locale.ROOT); i = tm.end(); }
        while (i < n) {
            char ch = c.charAt(i);
            if (ch == '#' || ch == '.') {
                int j = i + 1;
                while (j < n) {
                    char cj = c.charAt(j);
                    if (cj == '\\' && j + 1 < n) { j += 2; continue; }      // escaped character (md\:flex, #foo\.bar) stays in the identifier
                    if (!(Character.isLetterOrDigit(cj) || cj == '-' || cj == '_')) break;
                    j++;
                }
                String ident = c.substring(i + 1, j);
                if (ch == '#') put(attrs, "id", ident); else classes.addAll(words(ident));
                raw.addAll(rawTokens(ident));
                i = j;
            } else if (ch == '[') {
                int j = closing(c, i, '[', ']');
                String body = c.substring(i + 1, Math.max(i + 1, j));
                Matcher am = CSS_ATTR.matcher(body);
                if (am.find()) {
                    String key = am.group(1).replace("\\", "").toLowerCase(Locale.ROOT);
                    String val = am.group(2) != null ? am.group(2) : am.group(3) != null ? am.group(3) : am.group(4);
                    if ("style".equals(key)) positional = true;
                    else if ("class".equals(key)) classes.addAll(words(val));
                    else if (val != null) put(attrs, key, val);
                    if (val != null && !"style".equals(key)) raw.addAll(rawTokens(val));
                }
                i = j < 0 ? n : j + 1;
            } else if (ch == ':') {
                int j = i + 1;
                if (j < n && c.charAt(j) == ':') j++;
                int k = j;
                while (k < n && (Character.isLetterOrDigit(c.charAt(k)) || c.charAt(k) == '-')) k++;
                String pseudo = c.substring(j, k).toLowerCase(Locale.ROOT);
                String arg = "";
                if (k < n && c.charAt(k) == '(') {
                    int e = closing(c, k, '(', ')');
                    arg = c.substring(k + 1, Math.max(k + 1, e));
                    k = e < 0 ? n : e + 1;
                }
                if (POSITIONAL_PSEUDO.contains(pseudo)) positional = true;
                else if ("contains".equals(pseudo) || "has-text".equals(pseudo) || "text".equals(pseudo)) {
                    String lit = QUOTE_EDGES.matcher(arg).replaceAll("");
                    text.addAll(words(lit));
                    raw.addAll(rawTokens(lit));
                }
                i = k;
            } else {
                i++;
            }
        }
        return new CssCompound(tag, attrs, text, classes, positional, raw);
    }

    /** Top-level CSS compounds (split on descendant / child / sibling combinators outside brackets, parentheses and quotes). */
    static List<String> splitCss(String css) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        char quote = 0;
        String s = css.trim();
        int comma = topLevelIndex(s, ',');
        if (comma >= 0) s = s.substring(0, comma);       // a selector list: the first alternative stands for the target
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) { cur.append(ch); if (ch == quote) quote = 0; continue; }
            if (ch == '\'' || ch == '"') { quote = ch; cur.append(ch); continue; }
            if (ch == '[' || ch == '(') depth++;
            if (ch == ']' || ch == ')') depth = Math.max(0, depth - 1);
            if (depth == 0 && (Character.isWhitespace(ch) || ch == '>' || ch == '+' || ch == '~')) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
                continue;
            }
            cur.append(ch);
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /** Top-level XPath location steps (split on '/' outside predicates and quotes). */
    static List<String> splitXpath(String xp) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < xp.length(); i++) {
            char ch = xp.charAt(i);
            if (quote != 0) { cur.append(ch); if (ch == quote) quote = 0; continue; }
            if (ch == '\'' || ch == '"') { quote = ch; cur.append(ch); continue; }
            if (ch == '[' || ch == '(') depth++;
            if (ch == ']' || ch == ')') depth = Math.max(0, depth - 1);
            if (depth == 0 && ch == '/') {
                if (cur.length() > 0) { out.add(cur.toString().trim()); cur.setLength(0); }
                continue;
            }
            cur.append(ch);
        }
        if (cur.length() > 0) out.add(cur.toString().trim());
        out.removeIf(String::isEmpty);
        return out;
    }

    private static int topLevelIndex(String s, char target) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) { if (ch == quote) quote = 0; continue; }
            if (ch == '\'' || ch == '"') { quote = ch; continue; }
            if (ch == '[' || ch == '(') depth++;
            else if (ch == ']' || ch == ')') depth = Math.max(0, depth - 1);
            else if (depth == 0 && ch == target) return i;
        }
        return -1;
    }

    private static int closing(String s, int open, char o, char c) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) { if (ch == quote) quote = 0; continue; }
            if (ch == '\'' || ch == '"') { quote = ch; continue; }
            if (ch == o) depth++;
            else if (ch == c && --depth == 0) return i;
        }
        return -1;
    }

    /**
     * Meaningful lower-case words of an identifier or phrase: camelCase / kebab / snake split, letters of any script kept, no framework
     * noise, no build-generated fragments (CSS-module hash suffixes, CSS-in-JS class names, hash-like segments).
     */
    static List<String> words(String s) {
        if (s == null || s.isBlank()) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String piece : WHITESPACE.split(normalize(s).trim())) {
            String v = stripGenerated(piece);
            if (v.isEmpty()) continue;
            for (String raw : WORD_SPLIT.split(v)) {
                String t = raw.toLowerCase(Locale.ROOT);
                if (t.isEmpty() || NOISE.contains(t) || t.chars().allMatch(Character::isDigit) || HEX_LIKE.matcher(t).matches()) continue;
                if (t.codePointCount(0, t.length()) < 2 && !Character.isIdeographic(t.codePointAt(0))) continue;
                out.add(t);
            }
        }
        return dedupe(out);
    }

    /** Removes build-generated parts of a class / id value: a CSS-module "__hash" suffix, a CSS-in-JS class, hash-like segments. */
    static String stripGenerated(String v) {
        if (v == null) return "";
        if (CSS_IN_JS.matcher(v).matches()) return "";
        int dunder = v.indexOf("__");
        if (dunder > 0 && v.length() - dunder - 2 >= 4 && isHashLike(v.substring(dunder + 2))) v = v.substring(0, dunder);
        StringBuilder kept = new StringBuilder();
        for (String seg : SEGMENT_SPLIT.split(v)) {
            if (seg.isEmpty() || isHashLike(seg)) continue;
            if (kept.length() > 0) kept.append(' ');
            kept.append(seg);
        }
        return kept.toString();
    }

    /**
     * A machine-made segment: letters and digits mixed (x8k2m, 1a2b3c), or a short lower-first run that switches case at least twice with
     * no lowercase run longer than two (bdVaJa). Real words stay: line2, h1, 2fa, macOS, myAPI, getURL.
     */
    static boolean isHashLike(String seg) {
        if (seg == null || seg.length() < 4) return false;
        boolean letter = false, digit = false;
        int switches = 0, run = 0, maxLowerRun = 0;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (Character.isDigit(c)) { digit = true; run = 0; continue; }
            if (!Character.isLetter(c)) { run = 0; continue; }
            letter = true;
            if (Character.isLowerCase(c)) { run++; maxLowerRun = Math.max(maxLowerRun, run); }
            else { if (i > 0 && Character.isLowerCase(seg.charAt(i - 1))) switches++; run = 0; }
        }
        if (letter && digit) return !WORD_THEN_DIGITS.matcher(seg).matches() && !DIGITS_THEN_WORD.matcher(seg).matches();
        return seg.length() <= 8 && Character.isLowerCase(seg.charAt(0)) && switches >= 2 && maxLowerRun <= 2;
    }

    /** XPath predicates under not(...) describe what the target is NOT: they never become words of the target. */
    static String stripNegations(String step) {
        StringBuilder out = new StringBuilder(step.length());
        int i = 0;
        while (i < step.length()) {
            boolean boundary = i == 0 || !(Character.isLetterOrDigit(step.charAt(i - 1)) || step.charAt(i - 1) == '-' || step.charAt(i - 1) == '_');
            if (boundary && step.startsWith("not", i)) {
                int j = i + 3;
                while (j < step.length() && Character.isWhitespace(step.charAt(j))) j++;
                if (j < step.length() && step.charAt(j) == '(') {
                    int close = closing(step, j, '(', ')');
                    i = close < 0 ? step.length() : close + 1;
                    out.append("true()");
                    continue;
                }
            }
            out.append(step.charAt(i++));
        }
        return out.toString();
    }

    private static void put(Map<String, List<String>> m, String key, String value) {
        List<String> w = words(value);
        if (!w.isEmpty()) m.computeIfAbsent(key, k -> new ArrayList<>()).addAll(w);
    }

    private static List<String> dedupe(List<String> in) { return new ArrayList<>(new LinkedHashSet<>(in)); }

    private static String str(Map<String, ?> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static String lower(Object o) { return o == null ? null : String.valueOf(o).trim().toLowerCase(Locale.ROOT); }

    private static boolean blank(Object o) { return o == null || String.valueOf(o).isBlank(); }

    private static String norm(String s) { return s == null ? "" : WHITESPACE.matcher(normalize(s)).replaceAll(" ").trim().toLowerCase(Locale.ROOT); }

    /** Canonical (NFC) form: a decomposed "e" + accent and the precomposed letter are the same word. */
    private static String normalize(String s) {
        return java.text.Normalizer.isNormalized(s, java.text.Normalizer.Form.NFC) ? s : java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC);
    }

    @Override
    public String toString() {
        return "ColdIntent{" + kind + ", tag=" + tag + ", attrs=" + attrWords + ", text=" + textWords + ", class=" + classWords
                + ", ancestors=" + ancestorWords + ", positional=" + positional + ", info=" + String.format(Locale.ROOT, "%.2f/%.2f",
                locatorInformativeness(), contextInformativeness()) + "}";
    }

}

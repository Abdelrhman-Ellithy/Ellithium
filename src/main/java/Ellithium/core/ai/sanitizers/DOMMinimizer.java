package Ellithium.core.ai.sanitizers;

import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimizes DOM/XML page source before sending to an LLM.
 *
 * <p>Uses a multi-phase strategy:
 * <ol>
 *   <li><b>Phase 1 – Noise removal:</b> Strips script, style, SVG, noscript, comments,
 *       inline styles, event handlers, and excessively long data attributes.</li>
 *   <li><b>Phase 2 – Whitespace compression.</b></li>
 *   <li><b>Phase 3 – Semantic grouping:</b> Groups interactive elements by their
 *       enclosing semantic landmark (&lt;header&gt;, &lt;nav&gt;, &lt;main&gt;,
 *       &lt;form&gt;, &lt;aside&gt;, &lt;footer&gt;, &lt;section&gt;, &lt;dialog&gt;).
 *       This gives the LLM spatial awareness — it knows which form an input
 *       belongs to and which region a button is in.</li>
 *   <li><b>Phase 4 – Structural context:</b> Fills remaining token budget with
 *       page-level structural context (headings, titles, etc.).</li>
 * </ol>
 */
public class DOMMinimizer {

    /**
     * Returns the best possible DOM representation for an LLM prompt.
     *
     * <p>Strategy:</p>
     * <ol>
     *   <li>Try {@link AccessibilityTreeExtractor#extractTree(org.openqa.selenium.WebDriver)}
     *       — works on Chrome, Firefox, Safari, Edge, Appium WebView via JavaScript injection</li>
     *   <li>Fall back to {@link #minimize(String)} on raw page source for native mobile or
     *       when JS injection fails</li>
     * </ol>
     *
     * @param driver The WebDriver instance (any browser)
     * @return Compact DOM representation suitable for LLM context
     */
    public static String getOptimalDOMRepresentation(org.openqa.selenium.WebDriver driver) {
        return getOptimalDOMRepresentation(driver, null);
    }

    /**
     * Extracts DOM context with smart landmark and Tier 2 shortlist region preservation
     * when {@link HealingHints} are supplied, bounded cleanly for Tier-3 token efficiency.
     */
    public static String getOptimalDOMRepresentation(org.openqa.selenium.WebDriver driver, HealingHints hints) {
        // When Tier 2 shortlist finalists are already included in the prompt, keep AX context tight;
        // fallback/cold paths receive a slightly wider structural spine while preserving landmarks.
        int axBudget = (hints != null && !hints.isEmpty()) ? 2_800 : 4_200;
        String axTree = AccessibilityTreeExtractor.extractTree(driver, hints, axBudget);
        if (axTree != null && !axTree.isBlank()) {
            return axTree;
        }

        // Fallback: regex-based HTML minimization (native mobile / non-JS)
        Reporter.log("DOMMinimizer: AX tree unavailable, falling back to HTML minimization", LogLevel.DEBUG);
        String rawSource = driver.getPageSource();
        return minimize(rawSource, 4_500);
    }

    // Tags that are completely useless for locator healing
    private static final Pattern SCRIPT_TAG     = Pattern.compile("<script[^>]*>[\\s\\S]*?</script>",   Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_TAG      = Pattern.compile("<style[^>]*>[\\s\\S]*?</style>",     Pattern.CASE_INSENSITIVE);
    private static final Pattern SVG_TAG        = Pattern.compile("<svg[^>]*>[\\s\\S]*?</svg>",         Pattern.CASE_INSENSITIVE);
    private static final Pattern NOSCRIPT_TAG   = Pattern.compile("<noscript[^>]*>[\\s\\S]*?</noscript>", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMENT        = Pattern.compile("<!--[\\s\\S]*?-->",                  Pattern.CASE_INSENSITIVE);


    // Attribute noise
    private static final Pattern STYLE_ATTR     = Pattern.compile("\\s+style\\s*=\\s*(?:\"[^\"]*\"|'[^']*')", Pattern.CASE_INSENSITIVE);
    private static final Pattern EVENT_ATTR     = Pattern.compile("\\s+on\\w+\\s*=\\s*\"[^\"]*\"",      Pattern.CASE_INSENSITIVE);
    private static final Pattern LONG_DATA_ATTR = Pattern.compile("\\s+data-[\\w-]+\\s*=\\s*\"[^\"]{100,}\"", Pattern.CASE_INSENSITIVE);
    /** ARIA attributes whose values are only references to other elements' ids (IDREF / IDREFS). */
    private static final Pattern IDREF_ATTR = Pattern.compile(
            "\\s(aria-(?:controls|owns|activedescendant|labelledby|describedby|details|errormessage|flowto))\\s*=\\s*\"([^\"]*)\"",
            Pattern.CASE_INSENSITIVE);

    // Whitespace compression
    private static final Pattern MULTI_WHITESPACE = Pattern.compile("\\s{2,}");
    private static final Pattern EMPTY_LINES      = Pattern.compile("\\n\\s*\\n");

    /** Maximum characters to send to the LLM */
    private static final int MAX_OUTPUT_LENGTH = 15_000;

    /**
     * Interactive element regex — matches input, button, select, textarea, a, label, form.
     */
    private static final Pattern INTERACTIVE_ELEMENT = Pattern.compile(
            "<(input|button|select|textarea|a|label)(\\s[^>]*)?>(?:[\\s\\S]*?</\\1>)?",
            Pattern.CASE_INSENSITIVE);

    /**
     * Semantic landmark tags that provide spatial context.
     * Each interactive element is grouped under its nearest enclosing landmark.
     */
    private static final Pattern LANDMARK_OPEN = Pattern.compile(
            "<(header|nav|main|aside|footer|section|form|dialog)(\\s[^>]*)?>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LANDMARK_CLOSE = Pattern.compile(
            "</(header|nav|main|aside|footer|section|form|dialog)>",
            Pattern.CASE_INSENSITIVE);

    /**
     * Extracts key attributes from a landmark opening tag for display.
     * Captures id, class, name, aria-label, role.
     */
    private static final Pattern ATTR_EXTRACT = Pattern.compile(
            "\\s(id|class|name|aria-label|role|action|method)\\s*=\\s*\"([^\"]*)\"",
            Pattern.CASE_INSENSITIVE);

    /**
     * Removes machine-generated id references from ARIA IDREF attributes ({@code aria-controls}, {@code aria-owns}, ...): such
     * tokens are regenerated on every page load, carry no meaning for a reader and would make two loads of the same page give
     * different output. Stable references are kept; an attribute left with no reference is dropped.
     */
    static String stripVolatileIdRefs(String html) {
        if (html == null || html.isEmpty()) return html;
        Matcher m = IDREF_ATTR.matcher(html);
        StringBuilder sb = new StringBuilder(html.length());
        while (m.find()) {
            StringJoiner kept = new StringJoiner(" ");
            for (String token : m.group(2).trim().split("\\s+")) {
                if (!token.isEmpty() && !isVolatileIdToken(token)) kept.add(token);
            }
            String replacement = kept.length() == 0 ? "" : " " + m.group(1) + "=\"" + kept + "\"";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * A referenced id that is machine-generated: the shared auto-generated-id rule
     * ({@link Ellithium.core.ai.locators.LocatorTechniques#isAutoGeneratedId}) or a random-looking segment such as a base-36 or
     * nano-id token. Used for prompt hygiene only, never for a heal decision.
     */
    static boolean isVolatileIdToken(String token) {
        if (Ellithium.core.ai.locators.LocatorTechniques.isAutoGeneratedId(token)) return true;
        for (String segment : token.split("[-_:.]+")) {
            if (looksRandomSegment(segment)) return true;
        }
        return false;
    }

    /** At least 8 ASCII alphanumerics with letters and digits interleaved (4+ letter/digit switches), e.g. a base-36 token. */
    private static boolean looksRandomSegment(String segment) {
        if (segment.length() < 8) return false;
        int digits = 0, switches = 0;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c > 127 || !Character.isLetterOrDigit(c)) return false;
            if (Character.isDigit(c)) digits++;
            if (i > 0 && Character.isDigit(c) != Character.isDigit(segment.charAt(i - 1))) switches++;
        }
        return digits >= 2 && segment.length() - digits >= 2 && switches >= 4;
    }

    /** One candidate region of the candidate-first DOM: the shortlist ranks it covers, its landmark, nearest heading and raw HTML. */
    public record Region(List<Integer> labels, String landmark, String heading, String html) {}

    /** Cleans an HTML fragment with the minimizer's rules (hidden / script / style / svg / comments / noisy attributes / generated ids). */
    static String cleanFragment(String html) {
        if (html == null || html.isEmpty()) return "";
        // raw-text elements and comments first (their content may look like tags), then hidden subtrees, depth-balanced
        String c = COMMENT.matcher(html).replaceAll("");
        c = SCRIPT_TAG.matcher(c).replaceAll("");
        c = STYLE_TAG.matcher(c).replaceAll("");
        c = NOSCRIPT_TAG.matcher(c).replaceAll("");
        c = removeHiddenElements(c);
        c = SVG_TAG.matcher(c).replaceAll("<svg/>");
        c = STYLE_ATTR.matcher(c).replaceAll("");
        c = EVENT_ATTR.matcher(c).replaceAll("");
        c = LONG_DATA_ATTR.matcher(c).replaceAll("");
        c = stripVolatileIdRefs(c);
        c = MULTI_WHITESPACE.matcher(c).replaceAll(" ");
        return EMPTY_LINES.matcher(c).replaceAll("\n").trim();
    }

    /** Cuts at the last closed tag inside {@code cap} (never inside a tag). */
    static String capAtTag(String s, int cap) {
        if (s.length() <= cap) return s;
        int cut = s.lastIndexOf('>', cap - 1) + 1;
        if (cut <= 0) cut = cap;
        return s.substring(0, cut) + " <!-- region truncated -->";
    }

    /**
     * Candidate-first packing of the Tier-3 DOM within the same character cap: pass 1 = every shortlisted candidate's local region (deduplicated
     * by container, at most {@code regionMax} chars each, candidate marked data-ell-candidate="k"); pass 2 = the global minimized DOM fills
     * what is left of {@code maxChars}. Never longer than {@code maxChars}.
     */
    public static String packCandidateFirst(List<Region> regions, String pageSource, int maxChars, int regionMax) {
        int limit = Math.max(512, maxChars);
        StringBuilder sb = new StringBuilder();
        if (regions != null && !regions.isEmpty()) {
            sb.append("=== CANDIDATE REGIONS (local context of each shortlisted candidate; data-ell-candidate=\"k\" marks candidate [k]) ===\n");
            for (Region r : regions) {
                StringBuilder head = new StringBuilder("--- region of ");
                for (int i = 0; i < r.labels().size(); i++) head.append(i == 0 ? "" : ", ").append('[').append(r.labels().get(i)).append(']');
                if (r.landmark() != null && !r.landmark().isBlank()) head.append(" | landmark: ").append(r.landmark());
                if (r.heading() != null && !r.heading().isBlank()) head.append(" | heading: \"").append(r.heading().replace("\"", "'")).append('"');
                head.append(" ---\n");
                String body = capAtTag(cleanFragment(r.html()), Math.max(200, regionMax)) + "\n";
                if (sb.length() + head.length() + body.length() > limit) break;
                sb.append(head).append(body);
            }
        }
        String globalHeader = "=== PAGE (global minimized DOM) ===\n";
        int remaining = limit - sb.length() - globalHeader.length();
        if (remaining >= 512 && pageSource != null && !pageSource.isEmpty()) {
            String global = minimize(pageSource, remaining);
            if (global.length() > remaining) global = capAtTag(global, remaining - 30);
            sb.append(globalHeader).append(global);
        }
        String out = sb.toString();
        return out.length() <= limit ? out : capAtTag(out, limit - 30);
    }

    public static String minimize(String rawSource) {
        return minimize(rawSource, MAX_OUTPUT_LENGTH);
    }

    public static String minimize(String rawSource, int maxOutputLength) {
        if (rawSource == null || rawSource.isEmpty()) {
            return "";
        }

        int limit = Math.max(512, maxOutputLength);
        int originalLength = rawSource.length();
        String cleaned = rawSource;

        // Phase 0: raw-text elements and comments (their content may look like tags), then hidden subtrees, depth-balanced
        cleaned = COMMENT.matcher(cleaned).replaceAll("");
        cleaned = SCRIPT_TAG.matcher(cleaned).replaceAll("");
        cleaned = STYLE_TAG.matcher(cleaned).replaceAll("");
        cleaned = NOSCRIPT_TAG.matcher(cleaned).replaceAll("");
        cleaned = removeHiddenElements(cleaned);

        // Phase 1: Strip completely useless tags
        cleaned = SVG_TAG.matcher(cleaned).replaceAll("");

        // Phase 2: Strip noisy attributes
        // (keeps id, class, name, type, placeholder, aria-*, role, href, value, data-qa, data-testid)
        cleaned = STYLE_ATTR.matcher(cleaned).replaceAll("");
        cleaned = EVENT_ATTR.matcher(cleaned).replaceAll("");
        cleaned = LONG_DATA_ATTR.matcher(cleaned).replaceAll("");
        cleaned = stripVolatileIdRefs(cleaned);

        // Phase 3: Compress whitespace
        cleaned = MULTI_WHITESPACE.matcher(cleaned).replaceAll(" ");
        cleaned = EMPTY_LINES.matcher(cleaned).replaceAll("\n");
        cleaned = cleaned.trim();

        // Phase 4: Semantic grouping — group interactive elements by landmark region
        String groupedOutput = buildSemanticGroups(cleaned);

        // Phase 5: Fill remaining budget with page-level structural context
        int remainingBudget = limit - groupedOutput.length();
        String structuralContext = "";
        if (remainingBudget > 500) {
            structuralContext = extractStructuralContext(cleaned, remainingBudget);
        }

        String result = groupedOutput + structuralContext;

        // Final safety cap
        if (result.length() > limit) {
            // cut at the last complete line (or at least the last closed tag) inside the limit, never in the middle of a tag
            int cut = result.lastIndexOf('\n', limit);
            if (cut < limit / 2) cut = result.lastIndexOf('>', limit - 1) + 1;
            if (cut <= 0) cut = limit;
            result = result.substring(0, cut).stripTrailing() + "\n<!-- DOM truncated -->";
        }

        Reporter.log("DOM minimized: " + originalLength + " \u2192 " + result.length() + " chars", LogLevel.DEBUG);

        return result;
    }

    // ──────────────────────── Hidden elements (depth-balanced) ────────────────────────

    private static final Set<String> VOID_TAGS = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
            "param", "source", "track", "wbr");
    /** The boolean {@code hidden} attribute (not aria-hidden / data-hidden: those have a prefix before "hidden"). */
    private static final Pattern HIDDEN_ATTR = Pattern.compile("(?i)\\shidden(?=[\\s=/>]|$)");
    private static final Pattern STYLE_VALUE = Pattern.compile("(?i)\\sstyle\\s*=\\s*(\"[^\"]*\"|'[^']*')");
    private static final Pattern HIDING_STYLE = Pattern.compile("(?i)display\\s*:\\s*none|visibility\\s*:\\s*hidden");

    /** Tags examined while matching end tags in one call: keeps many unbalanced hidden tags from making the pass quadratic. */
    static final int MAX_TAG_SCANS = 200_000;

    /**
     * Removes every hidden element (the {@code hidden} attribute, or an inline style with {@code display:none} /
     * {@code visibility:hidden}) together with its whole subtree, found by depth-balanced tag matching (a nested same-name element does
     * not end it early; content after it is never eaten). A hidden void or self-closing element removes only itself; a hidden element
     * whose end tag is missing removes only its start tag. Attribute values may contain {@code >} (quotes are respected). Linear time.
     */
    static String removeHiddenElements(String html) {
        if (html == null || html.isEmpty() || html.indexOf('<') < 0) return html;
        StringBuilder out = new StringBuilder(html.length());
        int[] budget = {MAX_TAG_SCANS};
        int i = 0, n = html.length();
        while (i < n) {
            int lt = html.indexOf('<', i);
            if (lt < 0) { out.append(html, i, n); break; }
            out.append(html, i, lt);
            int gt = tagEnd(html, lt);
            if (gt < 0) { out.append(html, lt, n); break; }
            String name = startTagName(html, lt, gt);
            if (name != null && isHiddenTag(html.substring(lt, gt + 1))) {
                boolean selfClosing = html.charAt(gt - 1) == '/';
                if (selfClosing || VOID_TAGS.contains(name)) { i = gt + 1; continue; }
                int end = matchingEndTag(html, gt + 1, name, budget);
                i = end >= 0 ? end : gt + 1;          // unbalanced: drop only the start tag
                continue;
            }
            out.append(html, lt, gt + 1);
            i = gt + 1;
        }
        return out.toString();
    }

    /** Index of the {@code >} closing the tag that starts at {@code lt} (quoted attribute values may contain {@code >}); -1 if none. */
    private static int tagEnd(String s, int lt) {
        char quote = 0;
        for (int k = lt + 1; k < s.length(); k++) {
            char c = s.charAt(k);
            if (quote != 0) { if (c == quote) quote = 0; }
            else if (c == '"' || c == '\'') quote = c;
            else if (c == '>') return k;
        }
        return -1;
    }

    /** Lower-case name of a start tag spanning [lt, gt], or null for an end tag, comment, doctype or processing instruction. */
    private static String startTagName(String s, int lt, int gt) {
        int k = lt + 1;
        if (k >= gt || !Character.isLetter(s.charAt(k))) return null;
        int e = k;
        while (e < gt && (Character.isLetterOrDigit(s.charAt(e)) || s.charAt(e) == '-' || s.charAt(e) == ':')) e++;
        return s.substring(k, e).toLowerCase(Locale.ROOT);
    }

    private static boolean isHiddenTag(String tag) {
        if (HIDDEN_ATTR.matcher(tag).find()) return true;
        Matcher m = STYLE_VALUE.matcher(tag);
        while (m.find()) if (HIDING_STYLE.matcher(m.group(1)).find()) return true;
        return false;
    }

    /** Index just past the end tag that closes the {@code name} element whose content starts at {@code from}; -1 when it never closes. */
    private static int matchingEndTag(String s, int from, String name, int[] budget) {
        int depth = 1, i = from, n = s.length();
        while (i < n) {
            if (--budget[0] < 0) return -1;        // adversarial input: stop matching, drop start tags only
            int lt = s.indexOf('<', i);
            if (lt < 0) return -1;
            int gt = tagEnd(s, lt);
            if (gt < 0) return -1;
            if (lt + 1 < gt && s.charAt(lt + 1) == '/') {
                int k = lt + 2, e = k;
                while (e < gt && (Character.isLetterOrDigit(s.charAt(e)) || s.charAt(e) == '-' || s.charAt(e) == ':')) e++;
                if (s.substring(k, e).equalsIgnoreCase(name) && --depth == 0) return gt + 1;
            } else if (name.equals(startTagName(s, lt, gt)) && s.charAt(gt - 1) != '/') {
                depth++;
            }
            i = gt + 1;
        }
        return -1;
    }

    // ──────────────────────── Semantic Grouping ────────────────────────

    /**
     * Groups interactive elements by their enclosing semantic landmark.
     * Output format:
     * <pre>
     * --- &lt;nav id="main-nav"&gt; ---
     * &lt;a href="/login"&gt;Login&lt;/a&gt;
     * &lt;a href="/signup"&gt;Sign Up&lt;/a&gt;
     * --- &lt;form id="search" action="/search"&gt; ---
     * &lt;input name="q" placeholder="Search..."&gt;
     * &lt;button type="submit"&gt;Go&lt;/button&gt;
     * --- Ungrouped ---
     * &lt;button class="modal-close"&gt;×&lt;/button&gt;
     * </pre>
     */
    private static String buildSemanticGroups(String cleaned) {
        // Step 1: Find all landmark regions with their character ranges
        List<LandmarkRegion> landmarks = findLandmarkRegions(cleaned);

        // Step 2: Find all interactive elements
        List<InteractiveElement> elements = findInteractiveElements(cleaned);

        // Step 3: Assign each element to its deepest enclosing landmark
        Map<String, List<String>> grouped = new LinkedHashMap<>(); // preserves insertion order
        List<String> ungrouped = new ArrayList<>();

        for (InteractiveElement elem : elements) {
            LandmarkRegion deepest = findDeepestEnclosingLandmark(landmarks, elem.startPos, elem.endPos);
            if (deepest != null) {
                grouped.computeIfAbsent(deepest.label, k -> new ArrayList<>()).add(elem.html);
            } else {
                ungrouped.add(elem.html);
            }
        }

        // Step 4: Format output
        StringBuilder sb = new StringBuilder();
        int totalElements = 0;

        for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
            sb.append("--- ").append(entry.getKey()).append(" ---\n");
            for (String html : entry.getValue()) {
                sb.append(html).append("\n");
                totalElements++;
            }
        }

        if (!ungrouped.isEmpty()) {
            sb.append("--- Ungrouped ---\n");
            for (String html : ungrouped) {
                sb.append(html).append("\n");
                totalElements++;
            }
        }

        sb.insert(0, "<!-- INTERACTIVE ELEMENTS (" + totalElements + " found, grouped by region) -->\n");
        sb.append("<!-- END INTERACTIVE ELEMENTS -->\n");

        return sb.toString();
    }

    /**
     * Finds all semantic landmark regions in the cleaned DOM.
     * Handles nesting — a form inside a main section creates two regions.
     */
    private static List<LandmarkRegion> findLandmarkRegions(String cleaned) {
        List<LandmarkRegion> regions = new ArrayList<>();
        Deque<LandmarkRegion> stack = new ArrayDeque<>();

        // Find all opens
        Matcher openMatcher = LANDMARK_OPEN.matcher(cleaned);
        Matcher closeMatcher = LANDMARK_CLOSE.matcher(cleaned);

        // Collect all open/close events and sort by position
        List<TagEvent> events = new ArrayList<>();
        while (openMatcher.find()) {
            String tag = openMatcher.group(1).toLowerCase(java.util.Locale.ROOT);
            String attrs = openMatcher.group(2);
            String label = formatLandmarkLabel(tag, attrs);
            events.add(new TagEvent(openMatcher.start(), true, tag, label));
        }
        while (closeMatcher.find()) {
            events.add(new TagEvent(closeMatcher.start(), false, closeMatcher.group(1).toLowerCase(java.util.Locale.ROOT), null));
        }
        events.sort(Comparator.comparingInt(e -> e.position));

        // Process events using a stack to handle nesting
        for (TagEvent event : events) {
            if (event.isOpen) {
                LandmarkRegion region = new LandmarkRegion();
                region.tag = event.tag;
                region.label = event.label;
                region.startPos = event.position;
                region.depth = stack.size();
                stack.push(region);
            } else {
                // Pop matching tag
                if (!stack.isEmpty() && stack.peek().tag.equals(event.tag)) {
                    LandmarkRegion completed = stack.pop();
                    completed.endPos = event.position;
                    regions.add(completed);
                }
            }
        }

        return regions;
    }

    /**
     * Finds all interactive elements with their positions.
     */
    private static List<InteractiveElement> findInteractiveElements(String cleaned) {
        List<InteractiveElement> elements = new ArrayList<>();
        Matcher matcher = INTERACTIVE_ELEMENT.matcher(cleaned);
        while (matcher.find()) {
            String html = matcher.group().trim();
            if (html.length() < 500) { // Skip data URIs / absurdly long inline content
                elements.add(new InteractiveElement(html, matcher.start(), matcher.end()));
            }
        }
        return elements;
    }

    /**
     * Finds the deepest (most specific) landmark that fully contains the element.
     */
    private static LandmarkRegion findDeepestEnclosingLandmark(List<LandmarkRegion> landmarks,
                                                               int elemStart, int elemEnd) {
        LandmarkRegion deepest = null;
        for (LandmarkRegion region : landmarks) {
            if (region.startPos <= elemStart && region.endPos >= elemEnd
                    && (deepest == null || region.depth > deepest.depth)) {
                deepest = region;
            }
        }
        return deepest;
    }

    /**
     * Formats a landmark tag + key attributes into a readable label.
     * Example: {@code <form id="login" action="/auth">} → {@code <form id="login" action="/auth">}
     */
    private static String formatLandmarkLabel(String tag, String rawAttrs) {
        if (rawAttrs == null || rawAttrs.isBlank()) return "<" + tag + ">";

        StringBuilder label = new StringBuilder("<").append(tag);
        Matcher attrMatcher = ATTR_EXTRACT.matcher(rawAttrs);
        while (attrMatcher.find()) {
            String attrName = attrMatcher.group(1);
            String attrValue = attrMatcher.group(2);
            // Truncate long class names
            if (attrName.equalsIgnoreCase("class") && attrValue.length() > 40) {
                attrValue = attrValue.substring(0, 37) + "...";
            }
            label.append(" ").append(attrName).append("=\"").append(attrValue).append("\"");
        }
        label.append(">");
        return label.toString();
    }

    // ──────────────────────── Structural Context ────────────────────────

    /**
     * Extracts page-level structural context: headings, title, meta info.
     * This gives the LLM page identity without wasting token budget on non-interactive elements.
     */
    private static final Pattern TITLE_TAG = Pattern.compile("<title[^>]*>([^<]+)</title>", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADING_TAG = Pattern.compile("<(h[1-3])[^>]*>([^<]+)</\\1>", Pattern.CASE_INSENSITIVE);

    private static String extractStructuralContext(String cleaned, int budget) {
        StringBuilder ctx = new StringBuilder("\n<!-- PAGE CONTEXT -->\n");

        // Extract title
        Matcher titleMatcher = TITLE_TAG.matcher(cleaned);
        if (titleMatcher.find()) {
            ctx.append("Page Title: ").append(titleMatcher.group(1).trim()).append("\n");
        }

        // Extract headings (h1-h3 only — deeper headings are usually noise)
        Matcher headingMatcher = HEADING_TAG.matcher(cleaned);
        while (headingMatcher.find() && ctx.length() < budget - 200) {
            ctx.append(headingMatcher.group(1).toUpperCase(java.util.Locale.ROOT)).append(": ")
               .append(headingMatcher.group(2).trim()).append("\n");
        }

        // If still within budget, add first chunk of cleaned DOM for structural context
        int remaining = budget - ctx.length();
        if (remaining > 500) {
            int contextEnd = Math.min(remaining, cleaned.length());
            ctx.append("\n<!-- STRUCTURAL CONTEXT (page start) -->\n");
            ctx.append(cleaned, 0, contextEnd);
        }

        return ctx.toString();
    }

    // ──────────────────────── Internal Models ────────────────────────

    private static class LandmarkRegion {
        String tag;
        String label;
        int startPos;
        int endPos;
        int depth;
    }

    private static class InteractiveElement {
        final String html;
        final int startPos;
        final int endPos;

        InteractiveElement(String html, int startPos, int endPos) {
            this.html = html;
            this.startPos = startPos;
            this.endPos = endPos;
        }
    }

    private static class TagEvent {
        final int position;
        final boolean isOpen;
        final String tag;
        final String label;

        TagEvent(int position, boolean isOpen, String tag, String label) {
            this.position = position;
            this.isOpen = isOpen;
            this.tag = tag;
            this.label = label;
        }
    }
}

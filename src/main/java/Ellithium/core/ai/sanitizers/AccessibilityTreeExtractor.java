package Ellithium.core.ai.sanitizers;

import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.WebDriver;

/**
 * Universal Accessibility Tree extraction via JavaScript injection.
 *
 * <p>Instead of using Chrome DevTools Protocol (CDP), which only works on Chromium,
 * this extractor injects a JavaScript function via {@link JavascriptExecutor} that
 * walks the DOM and builds an accessibility-like tree. This approach works on
 * <b>all browsers</b>: Chrome, Firefox, Safari, Edge, and Appium WebViews.</p>
 *
 * <p>For each visible, interactive element it captures:</p>
 * <ul>
 *   <li><b>role</b> — explicit ARIA 1.2 role, else the implicit HTML-AAM role (internal BrowserScripts.AX_CORE_JS)</li>
 *   <li><b>name</b> — the W3C AccName 1.2 accessible name (internal BrowserScripts.AX_CORE_JS); never the text typed into a field</li>
 *   <li><b>id, name attribute, data-testid, type, href, class</b> — for locator reconstruction</li>
 *   <li><b>states</b> — checked / mixed, disabled, readonly, expanded, selected, required, pressed, current</li>
 *   <li><b>landmarks</b> — banner, navigation, main, complementary, contentinfo, named form / region, search, dialog</li>
 * </ul>
 *
 * <p>The same role / name / state functions feed the Tier-1/2 candidate harvest and the baseline capture
 * ({@code struct.axr / axn / axs}), so all three tiers see one accessibility computation.</p>
 *
 * <p>The output is a compact, human-readable text tree that is 10-50x smaller than
 * raw HTML and far more semantically meaningful for LLMs.</p>
 *
 * <p>For native Appium (no JavaScript support), falls back to
 * {@code DOMMinimizer.minimize(driver.getPageSource())}.</p>
 */
public class AccessibilityTreeExtractor {

    /** Maximum output length in characters (~2000 tokens for most LLMs) */
    private static final int MAX_OUTPUT_LENGTH = 8_000;


    /** Roles that make a tree line an interactive control (the tree lists these, headings and landmarks). */
    private static final String AX_TREE_SCRIPT = Ellithium.core.ai.internal.BrowserScripts.AX_CORE_JS + """
            return (function() {
                __AX_STYLE = true;
                var LANDMARKS = {banner:1,complementary:1,contentinfo:1,form:1,main:1,navigation:1,region:1,search:1,dialog:1,alertdialog:1};
                var WIDGETS = {button:1,link:1,textbox:1,searchbox:1,combobox:1,listbox:1,checkbox:1,radio:1,'switch':1,slider:1,spinbutton:1,
                  tab:1,menuitem:1,menuitemcheckbox:1,menuitemradio:1,option:1,treeitem:1,gridcell:1};

                function isVisible(el) {
                    if (el.getAttribute('aria-hidden') === 'true' || el.hidden) return false;
                    if (el.hasAttribute && el.hasAttribute('inert')) return false;
                    var style = window.getComputedStyle(el);
                    if (style.display === 'none' || style.visibility === 'hidden') return false;
                    if (style.display === 'contents') return true;   // no box of its own, but its children render
                    if (el.offsetWidth === 0 && el.offsetHeight === 0 && el.getClientRects().length === 0) return false;
                    return true;
                }

                function getAttrs(el, states) {
                    var attrs = [], t = __axTag(el), v;
                    if ((v = __axAttr(el, 'id'))) attrs.push('id=' + v);
                    if ((v = __axAttr(el, 'name'))) attrs.push('name=' + v);
                    if ((v = __axAttr(el, 'data-testid'))) attrs.push('data-testid=' + v);
                    if (t === 'input') attrs.push('type=' + __axInputType(el));
                    var href = (t === 'a' || t === 'area') ? __axAttr(el, 'href') : null;
                    if (href && !/^\\s*javascript:/i.test(href)) {
                        href = href.trim();
                        if (href.length > 110) {
                            var qIdx = href.indexOf('?');
                            href = (qIdx > 8 && qIdx < 110) ? href.substring(0, qIdx) : href.substring(0, 107) + '...';
                        }
                        if (href.length > 0) attrs.push('href="' + href + '"');
                    }
                    if (states) attrs.push(states);
                    var cls = __axClean(__axAttr(el, 'class'), 1000);
                    if (cls.length > 90) {
                        var kept = [], len = 0, toks = cls.split(' ');
                        for (var k = 0; k < toks.length; k++) {
                            if (!toks[k]) continue;
                            if (len + toks[k].length + 1 > 90) break;
                            kept.push(toks[k]);
                            len += toks[k].length + 1;
                        }
                        cls = kept.length > 0 ? kept.join(' ') : cls.substring(0, 90);
                    }
                    if (cls.length > 0) attrs.push('class="' + cls + '"');
                    return attrs.join(' ');
                }

                var output = [], depthOfLandmarks = 0;

                function walk(node) {
                    if (!node || node.nodeType !== 1 || !isVisible(node)) return;
                    var tag = __axTag(node), role = __axRole(node);
                    var isLandmark = !!(role && LANDMARKS[role]);
                    var isHeading = role === 'heading';
                    var isInteractive = !!(role && WIDGETS[role]) || tag === 'label' || __axAttr(node, 'data-testid') !== null;
                    if (isLandmark) {
                        var lmAttrs = '', id = __axAttr(node, 'id'), al = __axAttr(node, 'aria-label');
                        if (id) lmAttrs += ' id=' + id;
                        if (al) lmAttrs += ' "' + __axClean(al, 80) + '"';
                        if (tag === 'form' && __axAttr(node, 'action')) lmAttrs += ' action=' + __axAttr(node, 'action');
                        output.push('  '.repeat(Math.min(depthOfLandmarks, 7)) + '[' + role + lmAttrs + ']');
                        depthOfLandmarks++;
                    }
                    if (isInteractive || isHeading) {
                        var name = __axName(node, role);
                        var line = '  '.repeat(Math.min(depthOfLandmarks, 8)) + (role || tag);
                        if (name) line += ' "' + name + '"';
                        var attrs = getAttrs(node, __axStates(node));
                        if (attrs) line += ' ' + attrs;
                        output.push(line);
                    }
                    for (var c = node.firstElementChild; c; c = c.nextElementSibling) walk(c);
                    if (node.shadowRoot) for (var s = node.shadowRoot.firstElementChild; s; s = s.nextElementSibling) walk(s);
                    if (isLandmark) depthOfLandmarks--;
                }

                var title = document.title;
                if (title) output.push('Page: ' + title.trim());
                var url = window.location.href;
                var proto = (window.location.protocol || '').toLowerCase();
                if (proto === 'file:') url = 'local-snapshot';                     // never send local paths
                else if (proto === 'data:' || proto === 'blob:' || proto === 'about:') url = 'inline-document';
                if (url) output.push('URL: ' + url);
                output.push('');
                walk(document.body);
                return output.join('\\n');
            })();
            """;

    /**
     * Extracts an accessibility tree representation from the current page.
     *
     * <p>Uses JavaScript injection via {@link JavascriptExecutor}, which works on
     * all browsers (Chrome, Firefox, Safari, Edge) and Appium WebViews.</p>
     *
     * <p>For native Appium drivers that don't support JavaScript, returns {@code null}
     * so the caller can fall back to {@link DOMMinimizer}.</p>
     *
     * @param driver The WebDriver instance
     * @return Compact accessibility tree text, or null if extraction failed
     */
    public static String extractTree(WebDriver driver) {
        return extractTree(driver, null);
    }

    /**
     * Extracts a structured Accessibility Tree from the browser DOM, using smart structural
     * pruning around landmarks and Tier 2 shortlisted candidates whenever the full tree exceeds
     * {@link #MAX_OUTPUT_LENGTH}.
     */
    public static String extractTree(WebDriver driver, HealingHints hints) {
        return extractTree(driver, hints, MAX_OUTPUT_LENGTH);
    }

    /**
     * Tier-3 entry point: the JavaScript tree for any browser or Appium WebView; for an Appium driver in a NATIVE context (where page
     * JavaScript is unavailable) the platform accessibility hierarchy from {@code getPageSource()} pruned to accessible nodes. Never throws;
     * returns "" when nothing can be extracted.
     */
    public static String extractForTier3(WebDriver driver, HealingHints hints, int maxOutputLength) {
        if (driver == null) return "";
        try {
            if (isNativeAppContext(driver)) {
                return nativeTree(driver.getPageSource(), maxOutputLength);
            }
            String tree = extractTree(driver, hints, maxOutputLength);
            if (tree != null && !tree.isBlank()) return tree;
            String src = driver.getPageSource();
            if (looksLikeNativeHierarchy(src)) return nativeTree(src, maxOutputLength);
        } catch (Exception e) {
            Reporter.log("AccessibilityTreeExtractor: Tier-3 extraction unavailable (" + e.getClass().getSimpleName() + ")", LogLevel.DEBUG);
        }
        return "";
    }

    /**
     * True for an Appium-style driver whose current context is native. Detected reflectively through a public {@code getContext()} method,
     * so plain browsers, RemoteWebDriver and Grid never match.
     */
    public static boolean isNativeAppContext(Object driver) {
        try {
            java.lang.reflect.Method m = driver.getClass().getMethod("getContext");
            Object ctx = m.invoke(driver);
            return ctx != null && ctx.toString().toUpperCase(java.util.Locale.ROOT).startsWith("NATIVE");
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean looksLikeNativeHierarchy(String src) {
        if (src == null) return false;
        String head = src.trim();
        head = head.substring(0, Math.min(300, head.length())).toLowerCase(java.util.Locale.ROOT);
        return head.contains("<hierarchy") || head.contains("<appiumaut") || head.contains("xcuielementtype") || head.contains("android.widget");
    }

    /**
     * Prunes an Appium page-source XML (Android UiAutomator2 or iOS XCUITest) to the accessible / interactive nodes: one indented line per
     * node with its short class, accessible name (content-desc / label / name / text) and identifying or state attributes; invisible nodes
     * and their subtrees are skipped. DTDs and external entities are disabled.
     */
    static String nativeTree(String xml, int maxOutputLength) {
        if (xml == null || xml.isBlank()) return "";
        try {
            javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            allowDeepScreens(f);
            org.w3c.dom.Document doc = f.newDocumentBuilder().parse(new org.xml.sax.InputSource(new java.io.StringReader(xml)));
            StringBuilder out = new StringBuilder();
            walkNative(doc.getDocumentElement(), 0, out, Math.max(512, maxOutputLength));
            return out.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** Java stops at 100 levels, and then nothing of the screen would be left. Nested layouts and lists can be deeper. */
    private static void allowDeepScreens(javax.xml.parsers.DocumentBuilderFactory f) {
        try {
            f.setAttribute("jdk.xml.maxElementDepth", "1000");
        } catch (IllegalArgumentException e) {
            // Another parser on the class path has no such limit.
        }
    }

    private static void walkNative(org.w3c.dom.Element el, int depth, StringBuilder out, int cap) {
        if (out.length() >= cap) return;
        if ("false".equalsIgnoreCase(el.getAttribute("displayed")) || "false".equalsIgnoreCase(el.getAttribute("visible"))) return;
        String cls = el.getAttribute("class");
        if (cls == null || cls.isBlank()) cls = el.getAttribute("type");
        if (cls == null || cls.isBlank()) cls = el.getTagName();
        String shortCls = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
        String name = firstNonBlank(el.getAttribute("content-desc"), el.getAttribute("label"), el.getAttribute("name"), el.getAttribute("text"),
                el.getAttribute("value"));
        String rid = el.getAttribute("resource-id");
        boolean clickable = "true".equalsIgnoreCase(el.getAttribute("clickable")) || "true".equalsIgnoreCase(el.getAttribute("focusable"))
                || shortCls.matches("(?i).*(Button|EditText|TextField|SecureTextField|Switch|CheckBox|RadioButton|Spinner|Link|Cell|Tab).*");
        if (!name.isEmpty() || (rid != null && !rid.isBlank()) || clickable) {
            StringBuilder line = new StringBuilder("  ".repeat(Math.min(depth, 12))).append(shortCls);
            if (!name.isEmpty()) line.append(" \"").append(name.length() > 120 ? name.substring(0, 117) + "..." : name).append('"');
            if (rid != null && !rid.isBlank()) line.append(" id=").append(rid);
            if (clickable) line.append(" clickable");
            for (String st : new String[]{"checked", "selected", "enabled", "focused"}) {
                String v = el.getAttribute(st);
                if ("checked".equals(st) || "selected".equals(st) || "focused".equals(st)) { if ("true".equalsIgnoreCase(v)) line.append(' ').append(st); }
                else if ("false".equalsIgnoreCase(v)) line.append(" disabled");
            }
            if (out.length() + line.length() + 1 > cap) return;
            out.append(line).append('\n');
        }
        org.w3c.dom.NodeList kids = el.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++)
            if (kids.item(i) instanceof org.w3c.dom.Element child) walkNative(child, depth + 1, out, cap);
    }

    private static String firstNonBlank(String... v) {
        for (String s : v) if (s != null && !s.isBlank()) return s.trim();
        return "";
    }

    /**
     * Extracts a structured Accessibility Tree pruned to {@code maxOutputLength} characters.
     */
    public static String extractTree(WebDriver driver, HealingHints hints, int maxOutputLength) {
        if (!(driver instanceof JavascriptExecutor jsExecutor)) {
            Reporter.log("AccessibilityTreeExtractor: Driver does not support JavascriptExecutor — skipping AX tree", LogLevel.DEBUG);
            return null;
        }

        try {
            Object result = jsExecutor.executeScript(AX_TREE_SCRIPT);
            if (result == null) {
                Reporter.log("AccessibilityTreeExtractor: Script returned null", LogLevel.WARN);
                return null;
            }

            String axTree = result.toString();
            int cap = Math.max(512, maxOutputLength);

            // Safety cap — preserve landmarks + Tier 2 candidate regions when possible
            if (axTree.length() > cap) {
                axTree = prunePreservingLandmarksAndHints(axTree, hints, cap);
            }

            Reporter.log("AccessibilityTreeExtractor: Captured " + axTree.length() + " chars", LogLevel.DEBUG);
            return axTree;

        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg != null) {
                int nl = msg.indexOf('\n');
                if (nl > 0) msg = msg.substring(0, nl);
            }
            Reporter.log("AccessibilityTreeExtractor: JS extraction failed: " + msg
                    + " — falling back to DOMMinimizer", LogLevel.DEBUG);
            return null;
        }
    }

    /**
     * Structurally prunes an oversized AX tree while preserving page header, structural
     * landmarks, and regions matching Tier 2's shortlisted candidates. Falls back to clean
     * head truncation only when the input contains neither landmarks nor candidate hints.
     */
    static String prunePreservingLandmarksAndHints(String axTree, HealingHints hints, int maxChars) {
        if (axTree == null || axTree.length() <= maxChars) return axTree;

        java.util.List<String> hintTokens = extractHintTokens(hints);
        String[] lines = axTree.split("\n", -1);

        boolean[] isHeader = new boolean[lines.length];
        boolean[] isLandmark = new boolean[lines.length];
        boolean[] isHintMatch = new boolean[lines.length];
        boolean[] selected = new boolean[lines.length];

        int headerLines = Math.min(3, lines.length);
        boolean hasLandmarks = false;
        boolean hasHintMatches = false;

        for (int i = 0; i < lines.length; i++) {
            String lower = lines[i].toLowerCase(java.util.Locale.ROOT);
            if (i < headerLines || lower.startsWith("page:") || lower.startsWith("title:")
                    || lower.startsWith("--- accessibility")) {
                isHeader[i] = true;
            }
            if (isLandmarkLine(lower)) {
                isLandmark[i] = true;
                hasLandmarks = true;
            }
            if (!hintTokens.isEmpty() && lineMatchesAnyToken(lower, hintTokens)) {
                isHintMatch[i] = true;
                hasHintMatches = true;
            }
        }

        if (!hasLandmarks && !hasHintMatches) {
            return axTree.substring(0, maxChars) + "\n<!-- AX tree truncated at " + maxChars + " chars -->";
        }

        // Priority 1: header lines + Tier 2 candidate matches and immediate structural neighbors
        String footer = "<!-- AX tree truncated at " + maxChars + " chars (landmarks + Tier 2 regions preserved) -->";
        String prunedMarker = "  ... [pruned]\n";
        int footerReserve = footer.length() + 1;
        int gapReserve = Math.min(256, Math.max(64, maxChars / 32));
        int usedChars = 0;
        int budget = Math.max(256, maxChars - footerReserve - gapReserve);

        for (int i = 0; i < lines.length; i++) {
            if (isHeader[i] && usedChars + lines[i].length() + 1 <= budget) {
                selected[i] = true;
                usedChars += lines[i].length() + 1;
            }
        }
        for (int i = 0; i < lines.length; i++) {
            if (!isHintMatch[i]) continue;
            // Include nearest preceding landmark so the candidate keeps container context
            int anc = findNearestPrecedingLandmark(lines, isLandmark, i);
            if (anc >= 0 && !selected[anc] && usedChars + lines[anc].length() + 1 <= budget) {
                selected[anc] = true;
                usedChars += lines[anc].length() + 1;
            }
            int from = Math.max(0, i - 1);
            int to = Math.min(lines.length - 1, i + 1);
            for (int k = from; k <= to; k++) {
                if (!selected[k] && usedChars + lines[k].length() + 1 <= budget) {
                    selected[k] = true;
                    usedChars += lines[k].length() + 1;
                }
            }
        }

        // Priority 2: structural landmark spine
        for (int i = 0; i < lines.length; i++) {
            if (isLandmark[i] && !selected[i] && usedChars + lines[i].length() + 1 <= budget) {
                selected[i] = true;
                usedChars += lines[i].length() + 1;
            }
        }

        // Priority 3: fill remaining budget with early top-of-page lines
        for (int i = 0; i < lines.length; i++) {
            if (!selected[i] && usedChars + lines[i].length() + 1 <= budget) {
                selected[i] = true;
                usedChars += lines[i].length() + 1;
            }
        }

        StringBuilder out = new StringBuilder(Math.min(axTree.length(), maxChars));
        int emitLimit = Math.max(0, maxChars - footer.length());
        boolean inGap = false;
        for (int i = 0; i < lines.length; i++) {
            if (selected[i]) {
                int lineLen = lines[i].length() + 1;
                if (inGap && out.length() + prunedMarker.length() + lineLen <= emitLimit) {
                    out.append(prunedMarker);
                }
                inGap = false;
                if (out.length() + lineLen > emitLimit) break;
                out.append(lines[i]).append('\n');
            } else {
                inGap = true;
            }
        }
        out.append(footer);
        return out.toString();
    }

    private static boolean isLandmarkLine(String trimmedLower) {
        if (trimmedLower == null) return false;
        String t = trimmedLower.trim();
        String[] prefixes = {
                "navigation", "main", "banner", "contentinfo",
                "complementary", "search", "region", "form", "dialog", "heading"
        };
        for (String p : prefixes) {
            if (t.startsWith("[" + p + "]") || t.startsWith("[" + p + " ")) {
                return true;
            }
        }
        return false;
    }

    private static int findNearestPrecedingLandmark(String[] lines, boolean[] isLandmark, int idx) {
        int targetIndent = leadingSpaces(lines[idx]);
        int firstLandmark = -1;
        for (int j = idx - 1; j >= 0; j--) {
            if (!isLandmark[j]) continue;
            if (firstLandmark < 0) firstLandmark = j;
            if (leadingSpaces(lines[j]) <= targetIndent) return j;
        }
        return firstLandmark;
    }

    private static int leadingSpaces(String s) {
        if (s == null) return 0;
        int n = 0;
        while (n < s.length() && s.charAt(n) == ' ') n++;
        return n;
    }

    private static final java.util.Set<String> GENERIC_HINT_STOPWORDS = java.util.Set.of(
            "nav", "menu", "home", "link", "button", "submit", "close", "search",
            "more", "next", "back", "prev", "page", "main", "item", "http", "https", "www"
    );

    private static java.util.List<String> extractHintTokens(HealingHints hints) {
        java.util.List<String> tokens = new java.util.ArrayList<>();
        if (hints == null) return tokens;
        for (HealingHints.Tier2Candidate c : hints.getTier2TopCandidates()) {
            addToken(tokens, c.id(), 3, true);
            addToken(tokens, c.name(), 3, true);
            addToken(tokens, c.ariaLabel(), 5, false);
            addToken(tokens, c.text(), 5, false);
            addToken(tokens, c.href(), 6, false);
        }
        if (tokens.isEmpty()) {
            for (HealingHints.CandidateHint ch : hints.shortlist()) {
                java.util.Map<String, Object> attrs = ch.attrs();
                if (attrs != null) {
                    addToken(tokens, HealingHints.firstNonBlank(attrs, "id"), 3, true);
                    addToken(tokens, HealingHints.firstNonBlank(attrs, "name"), 3, true);
                    addToken(tokens, HealingHints.firstNonBlank(attrs, "aria", "aria-label", "ariaLabel"), 5, false);
                    addToken(tokens, HealingHints.firstNonBlank(attrs, "text", "innerText", "value"), 5, false);
                }
                if (tokens.size() >= 30) break;
            }
        }
        return tokens;
    }

    private static void addToken(java.util.List<String> tokens, String raw, int minLen, boolean isIdentifier) {
        if (raw == null || raw.isBlank()) return;
        String clean = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (clean.endsWith("...")) clean = clean.substring(0, clean.length() - 3).trim();
        if (clean.length() < minLen) return;
        if (!isIdentifier && GENERIC_HINT_STOPWORDS.contains(clean)) return;
        String key = isIdentifier && clean.length() < 5 ? "id=" + clean : clean;
        if (!tokens.contains(key)) {
            tokens.add(key);
        }
    }

    private static boolean lineMatchesAnyToken(String lowerLine, java.util.List<String> tokens) {
        for (String t : tokens) {
            if (t.startsWith("id=")) {
                String raw = t.substring(3);
                if (lowerLine.contains("id=" + raw) || lowerLine.contains("id=\"" + raw + "\"")
                        || lowerLine.contains("name=" + raw) || lowerLine.contains("name=\"" + raw + "\"")) {
                    return true;
                }
            } else if (lowerLine.contains(t)) {
                return true;
            }
        }
        return false;
    }
}

package Ellithium.core.ai.scoring;

import Ellithium.core.ai.healing.SemanticLocatorResolver;
import Ellithium.core.ai.models.ElementFingerprint;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Builds the canonical query string for Tier 3 / Tier 4. */
public class SemanticQueryBuilder {
    // compiled once (were String.matches / replaceAll / split calls that compile the regex on every call)
    private static final java.util.regex.Pattern WHITESPACE_RUN = java.util.regex.Pattern.compile("\\s+");
    private static final java.util.regex.Pattern DIGITS_ONLY = java.util.regex.Pattern.compile("\\d+");
    private static final java.util.regex.Pattern HREF_PATH_PUNCTUATION = java.util.regex.Pattern.compile("[/?&=#._-]");
    private static final java.util.regex.Pattern HOST_PUNCTUATION_RUN = java.util.regex.Pattern.compile("[._-]+");


    private static final Pattern CAMEL_SPLIT =
            Pattern.compile("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[-_]");

    private static final Pattern BY_VALUE = Pattern.compile("By\\.[a-zA-Z]+:\\s*(.*)");

    private static final Pattern XPATH_PREDICATE_LITERAL =
            Pattern.compile("@(?:id|name|class|aria-label|placeholder|data-testid|data-test|data-cy|title|alt|href)\\s*=\\s*['\"]([^'\"]+)['\"]|" +
                            "text\\(\\)\\s*=\\s*['\"]([^'\"]+)['\"]|" +
                            "contains\\s*\\(\\s*(?:text\\(\\)|@[a-zA-Z\\-]+)\\s*,\\s*['\"]([^'\"]+)['\"]\\)");

    private static final Map<String, String> ACTION_EXPANSIONS = new LinkedHashMap<>();

    static {
        ACTION_EXPANSIONS.put("clickonelement",     "click press");
        ACTION_EXPANSIONS.put("click",              "click press");
        ACTION_EXPANSIONS.put("tap",                "click press");
        ACTION_EXPANSIONS.put("doubletap",          "double tap click");
        ACTION_EXPANSIONS.put("doubleclick",        "click press");
        ACTION_EXPANSIONS.put("rightclick",         "right click context menu");
        ACTION_EXPANSIONS.put("longpress",          "long press hold");
        ACTION_EXPANSIONS.put("javascriptclick",    "click press");
        ACTION_EXPANSIONS.put("senddata",           "type input enter text");
        ACTION_EXPANSIONS.put("settext",            "type input enter text");
        ACTION_EXPANSIONS.put("clearelement",       "type input enter text");
        ACTION_EXPANSIONS.put("uploadfile",         "type input enter text");
        ACTION_EXPANSIONS.put("uploadmultiplefiles","type input enter text");
        ACTION_EXPANSIONS.put("selectdropdown",     "select dropdown option choose");
        ACTION_EXPANSIONS.put("selectdropdownby",   "select dropdown option choose");
        ACTION_EXPANSIONS.put("gettext",            "read text label value");
        ACTION_EXPANSIONS.put("getattributevalue",  "read text label value");
        ACTION_EXPANSIONS.put("iselementclickable", "check clickable button");
        ACTION_EXPANSIONS.put("iselementenabled",   "check enabled button input");
        ACTION_EXPANSIONS.put("iselementselected",  "check selected option radio");
        ACTION_EXPANSIONS.put("iselementdisplayed", "check visible display present");
        ACTION_EXPANSIONS.put("iselementpresent",   "check visible display present");
        ACTION_EXPANSIONS.put("hoverelement",       "hover mouse over");
        ACTION_EXPANSIONS.put("hoveroverelement",   "hover mouse over");
        ACTION_EXPANSIONS.put("hoverandclick",      "hover mouse click");
        ACTION_EXPANSIONS.put("movetoelement",      "scroll move element");
        ACTION_EXPANSIONS.put("scrollintoelement",  "scroll into view");
        ACTION_EXPANSIONS.put("draganddrop",        "drag drop move");
        ACTION_EXPANSIONS.put("draganddropbyoffset","drag drop offset");
        ACTION_EXPANSIONS.put("swipe",              "swipe scroll gesture");
        ACTION_EXPANSIONS.put("scroll",             "scroll swipe");
        ACTION_EXPANSIONS.put("movesliderto",       "slider range move");
        ACTION_EXPANSIONS.put("movesliderbyoffset", "slider range offset");
        ACTION_EXPANSIONS.put("waitforelementtobeclickable", "wait clickable button appear");
        ACTION_EXPANSIONS.put("waitforelementtobevisible",   "wait visible appear present");
        ACTION_EXPANSIONS.put("waitforelementpresence",      "wait visible appear present");
        ACTION_EXPANSIONS.put("waitforvisibility",           "wait visible appear present");
        ACTION_EXPANSIONS.put("waitforelementtodisappear",   "wait disappear hidden loader");
    }

    private static final String[] METHOD_PREFIXES_V2 = {
            "click", "tap", "doubletap", "press", "longpress", "submit", "send", "senddata", "sendkeys",
            "type", "fill", "enter", "set", "settext", "input", "get", "gettext", "getvalue", "read",
            "extract", "fetch", "verify", "check", "assert", "select", "choose", "pick", "upload",
            "download", "clear", "reset", "hover", "focus", "scroll", "swipe", "waitfor", "wait", "is",
            "isdisplayed", "isenabled", "isselected", "navigate", "goto", "go", "open", "close",
            "dismiss", "accept", "cancel", "search", "filter", "sort", "expand", "collapse", "toggle",
            "enable", "disable", "add", "remove", "delete", "edit", "save", "update", "create",
            "confirm", "view", "perform",
    };
    static {
        Arrays.sort(METHOD_PREFIXES_V2, Comparator.comparingInt(String::length).reversed());
    }

    public static String buildFromContext(String actionType, String locatorValue,
                                          String methodName, ElementFingerprint fingerprint) {
        String lastText        = fingerprint != null ? fingerprint.getText()        : null;
        String lastId          = fingerprint != null ? fingerprint.getId()          : null;
        String lastAriaLabel   = fingerprint != null ? fingerprint.getAriaLabel()   : null;
        String lastPlaceholder = fingerprint != null ? fingerprint.getPlaceholder() : null;
        String lastDataTestId  = fingerprint != null ? fingerprint.getDataTestId()  : null;
        String lastTagName     = fingerprint != null ? fingerprint.getTagName()     : null;
        String lastRole        = fingerprint != null ? fingerprint.getRole()        : null;
        String lastType        = fingerprint != null ? fingerprint.getType()        : null;
        String lastResId       = fingerprint != null ? fingerprint.getResourceId()       : null;
        String lastAccId       = fingerprint != null ? fingerprint.getAccessibilityId()  : null;
        String lastContentDesc = fingerprint != null ? fingerprint.getContentDesc()      : null;
        String lastHref        = fingerprint != null ? fingerprint.getHref()             : null;

        boolean isReadable = SemanticLocatorResolver.ElementCategory.READ
                == SemanticLocatorResolver.categorizeAction(actionType);
        if (isReadable) {
            lastText = null;
            lastContentDesc = null;
        } else if (!isPresent(lastAriaLabel) && fingerprint != null) {
            if (isPresent(fingerprint.getLabel())) {
                lastAriaLabel = fingerprint.getLabel();
            } else if (isPresent(fingerprint.getAlt())) {
                lastAriaLabel = fingerprint.getAlt();
            }
        }

        // v3 (-Dai.model.version=v3): never emit an action token for actionless queries, and append the structured suffix. v2 is untouched.
        if ("v3".equals(Ellithium.core.ai.config.AIConfigLoader.getModelVersion())) {
            String act = V3Text.isActionless(actionType) ? null : actionType;
            String q = build(act, locatorValue, methodName, null,
                    lastText, lastId, lastAriaLabel, lastPlaceholder, lastDataTestId, lastTagName,
                    lastRole, lastType, lastResId, lastAccId, lastContentDesc, lastHref);
            return V3Text.join(q, V3Text.extras(fingerprint));
        }
        return build(actionType, locatorValue, methodName, null,
                lastText, lastId, lastAriaLabel, lastPlaceholder, lastDataTestId, lastTagName,
                lastRole, lastType, lastResId, lastAccId, lastContentDesc, lastHref);
    }

    /** Web-only overload — preserves byte-identical output for the existing parity fixtures
     *  (the role/type + mobile slots are passed as null and contribute no tokens). */
    public static String build(String actionType, String locatorValue, String methodName,
                               String hint,
                               String lastText, String lastId, String lastAriaLabel,
                               String lastPlaceholder, String lastDataTestId, String lastTagName) {
        return build(actionType, locatorValue, methodName, hint,
                lastText, lastId, lastAriaLabel, lastPlaceholder, lastDataTestId, lastTagName,
                null, null, null, null, null);
    }

    public static String build(String actionType, String locatorValue, String methodName,
                                String hint,
                                String lastText, String lastId, String lastAriaLabel,
                                String lastPlaceholder, String lastDataTestId, String lastTagName,
                                String lastRole, String lastType,
                                String lastResourceId, String lastAccessibilityId, String lastContentDesc) {
        return build(actionType, locatorValue, methodName, hint,
                lastText, lastId, lastAriaLabel, lastPlaceholder, lastDataTestId, lastTagName,
                lastRole, lastType, lastResourceId, lastAccessibilityId, lastContentDesc, null);
    }

    public static String build(String actionType, String locatorValue, String methodName,
                                String hint,
                                String lastText, String lastId, String lastAriaLabel,
                                String lastPlaceholder, String lastDataTestId, String lastTagName,
                                String lastRole, String lastType,
                                String lastResourceId, String lastAccessibilityId, String lastContentDesc,
                                String lastHref) {
        List<String> tokens = new ArrayList<>();

        if (isPresent(actionType)) {
            tokens.add(expandAction(actionType));
        }

        if (isPresent(locatorValue)) {
            String sanitized = sanitizeLocatorValue(locatorValue);
            if (!sanitized.isBlank()) {
                tokens.add(deCamelCase(sanitized));
            }
        }

        if (isPresent(methodName) && !isBoilerplateTestCaller(methodName)) {
            String stripped = deCamelCase(stripMethodPrefixV2(methodName));
            if (!stripped.isBlank()) {
                tokens.add(stripped);
            }
        }

        if (isPresent(hint)) {
            tokens.add(hint.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastText)) {
            tokens.add(lastText.substring(0, Math.min(100, lastText.length())).toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastId)) {
            tokens.add(deCamelCase(lastId));
        }

        if (isPresent(lastAriaLabel)) {
            tokens.add(lastAriaLabel.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastPlaceholder)) {
            tokens.add(lastPlaceholder.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastDataTestId)) {
            tokens.add(deCamelCase(lastDataTestId));
        }

        if (isPresent(lastTagName)) {
            tokens.add(lastTagName.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastRole)) {
            tokens.add(deCamelCase(lastRole));
        }

        if (isPresent(lastType)) {
            tokens.add(lastType.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastResourceId)) {
            int slash = lastResourceId.lastIndexOf('/');
            String resTail = slash >= 0 ? lastResourceId.substring(slash + 1) : lastResourceId;
            tokens.add(deCamelCase(resTail));
        }

        if (isPresent(lastAccessibilityId)) {
            tokens.add(deCamelCase(lastAccessibilityId));
        }

        if (isPresent(lastContentDesc)) {
            tokens.add(lastContentDesc.toLowerCase(java.util.Locale.ROOT));
        }

        if (isPresent(lastHref)) {
            String hrefTrim = lastHref.trim();
            String hrefLow = hrefTrim.toLowerCase(Locale.ROOT);
            boolean nonNav = hrefLow.startsWith("javascript:") || "#".equals(hrefTrim) || hrefLow.startsWith("about:blank");
            if (!nonNav) {
                boolean hasSpecificLabel = hasSpecificHumanLabel(lastText, lastAriaLabel, lastPlaceholder, hint);
                boolean isHashAnchor = hrefTrim.endsWith("#") || hrefTrim.contains("#");
                if (!(hasSpecificLabel && hrefTrim.endsWith("#"))) {
                    String path = ElementFingerprint.normalizeHrefPath(hrefTrim);
                    String tokensPath = WHITESPACE_RUN.matcher(HREF_PATH_PUNCTUATION.matcher(path).replaceAll(" ")).replaceAll(" ").trim();
                    if (tokensPath.length() <= 1 && hrefLow.contains("://")) {
                        String host = ElementFingerprint.extractNormalizedHost(hrefTrim);
                        if (host != null && !host.isBlank()) {
                            String hostTokens = WHITESPACE_RUN.matcher(HOST_PUNCTUATION_RUN.matcher(host).replaceAll(" ")).replaceAll(" ").trim();
                            if (!hostTokens.isEmpty()) tokensPath = keepFinalSlugTokens(hostTokens, 2);
                        }
                    }
                    if (!tokensPath.isEmpty()) {
                        String lowPath = tokensPath.toLowerCase(Locale.ROOT);
                        if (hasSpecificLabel) {
                            String slug = keepFinalSlugTokens(lowPath, 2);
                            if (!slug.isBlank()) tokens.add(slug);
                        } else if (!isHashAnchor || !lowPath.isBlank()) {
                            tokens.add(lowPath);
                        }
                    }
                }
            }
        }

        String joined = tokens.stream()
                .filter(SemanticQueryBuilder::isPresent)
                .collect(Collectors.joining(" "))
                .replace('\u00A0', ' ')
                .trim();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String tok : WHITESPACE_RUN.split(joined)) {
            if (!tok.isEmpty()) seen.add(tok);
        }
        return String.join(" ", seen);
    }

    static String stripMethodPrefixV2(String name) {
        if (name == null) return "";
        String low = name.toLowerCase(java.util.Locale.ROOT);
        for (String prefix : METHOD_PREFIXES_V2) {
            if (low.startsWith(prefix) && name.length() > prefix.length()
                    && Character.isUpperCase(name.charAt(prefix.length()))) {
                return name.substring(prefix.length());
            }
        }
        return name;
    }

    public static String deCamelCase(String identifier) {
        if (identifier == null || identifier.isBlank()) return "";
        String[] parts = CAMEL_SPLIT.split(identifier);
        return Arrays.stream(parts)
                .map(String::trim)
                .filter(p -> !p.isBlank())
                .map(String::toLowerCase)
                .collect(Collectors.joining(" "));
    }

    static String expandAction(String actionType) {
        if (actionType == null || actionType.isBlank()) return "";
        String key = actionType.toLowerCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
        if (ACTION_EXPANSIONS.containsKey(key)) {
            return ACTION_EXPANSIONS.get(key);
        }
        for (Map.Entry<String, String> entry : ACTION_EXPANSIONS.entrySet()) {
            if (key.startsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return switch (SemanticLocatorResolver.categorizeAction(actionType)) {
            case READ   -> "read text label value";
            case TYPE   -> "type input enter text";
            case CLICK  -> "click press";
            case SELECT -> "select dropdown option choose";
            case CHECK  -> "check visible display present";
            case WAIT   -> "wait visible appear present";
            default     -> deCamelCase(actionType);
        };
    }

    public static String sanitizeLocatorValue(String locatorOrValue) {
        if (locatorOrValue == null || locatorOrValue.isBlank()) return "";
        String val = extractLocatorValue(locatorOrValue);
        // If it's an XPath, extract only semantic predicate values, never raw positional tags or indices
        if (val.startsWith("/") || locatorOrValue.startsWith("By.xpath")) {
            List<String> semanticParts = new ArrayList<>();
            java.util.regex.Matcher m = XPATH_PREDICATE_LITERAL.matcher(val);
            while (m.find()) {
                for (int g = 1; g <= m.groupCount(); g++) {
                    String match = m.group(g);
                    if (match != null && !match.isBlank()) {
                        semanticParts.add(match);
                    }
                }
            }
            if (semanticParts.isEmpty()) {
                // Pure positional/structural XPath like /html[1]/body[1]/div[2]/ul[1]/li[1]/a[1]
                return "";
            }
            return String.join(" ", semanticParts);
        }
        return val;
    }

    static String extractLocatorValue(String locatorOrValue) {
        if (locatorOrValue == null) return "";
        java.util.regex.Matcher m = BY_VALUE.matcher(locatorOrValue.trim());
        return m.find() ? m.group(1).trim() : locatorOrValue.trim();
    }

    private static final Set<String> BOILERPLATE_CALLER_EXACT = Set.of(
            "unknown", "main", "run", "call", "execute", "invoke",
            "setup", "teardown", "beforeclass", "afterclass", "beforemethod", "aftermethod", "test"
    );

    private static final Pattern BOILERPLATE_CALLER_PATTERN = Pattern.compile(
            "^(?:test|should|when|given|benchmark|smoke|regression|e2e|scenario|spec)(?:$|[A-Z0-9_]).*"
                    + "|.*(?:Benchmark|Regression|Smoke|Scenario|Spec|E2e)$|^lambda\\$.*"
    );

    private static final Set<String> GENERIC_LINK_LABELS = Set.of(
            "more", "learn more", "read more", "see more", "view more", "details",
            "click", "click here", "here", "link", "go", "open", "view", "info"
    );

    static boolean isBoilerplateTestCaller(String methodName) {
        if (methodName == null || methodName.isBlank()) return true;
        String trimmed = methodName.trim();
        if (BOILERPLATE_CALLER_EXACT.contains(trimmed.toLowerCase(Locale.ROOT))) return true;
        return BOILERPLATE_CALLER_PATTERN.matcher(trimmed).matches();
    }

    private static boolean hasSpecificHumanLabel(String text, String ariaLabel, String placeholder, String hint) {
        for (String cand : new String[]{text, ariaLabel, placeholder, hint}) {
            if (cand == null) continue;
            String norm = WHITESPACE_RUN.matcher(cand).replaceAll(" ").trim();
            if (norm.length() >= 3 && !GENERIC_LINK_LABELS.contains(norm.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String keepFinalSlugTokens(String spaceSeparatedLowerPath, int maxTokens) {
        String[] parts = WHITESPACE_RUN.split(spaceSeparatedLowerPath);
        List<String> kept = new ArrayList<>();
        for (int i = parts.length - 1; i >= 0 && kept.size() < maxTokens; i--) {
            String tok = parts[i].trim();
            if (tok.length() < 2 || ElementFingerprint.GENERIC_HREF_TOKENS.contains(tok) || DIGITS_ONLY.matcher(tok).matches()) continue;
            kept.add(0, tok);
        }
        return String.join(" ", kept);
    }

    private static boolean isPresent(String s) {
        return s != null && !s.isBlank();
    }
}

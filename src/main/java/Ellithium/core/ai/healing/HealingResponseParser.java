package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.HealingResult;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import io.appium.java_client.AppiumBy;
import org.openqa.selenium.By;

import java.util.ArrayList;
import java.util.List;

class HealingResponseParser {

    /**
     * Parsed Tier-3 answer. {@code bestCandidateIndex} / {@code confidence} carry the v4 second head (the model's most likely shortlisted
     * candidate and its confidence, also on ABSTAIN); -1 / NaN when absent or out of range. Only {@code candidates} drives Gated accepts.
     */
    record ParseOutcome(List<HealingResult> candidates, boolean validStructure, boolean explicitAbstention,
                        int bestCandidateIndex, double confidence, String reason) {
        ParseOutcome(List<HealingResult> candidates, boolean validStructure, boolean explicitAbstention) {
            this(candidates, validStructure, explicitAbstention, -1, Double.NaN, "");
        }
    }

    private static final java.util.regex.Pattern FENCE_OPEN = java.util.regex.Pattern.compile("^```[a-zA-Z]*\\s*");
    private static final java.util.regex.Pattern FENCE_CLOSE = java.util.regex.Pattern.compile("\\s*```$");

    /** The answer without a leading / trailing markdown fence. */
    static String stripFence(String response) {
        String cleaned = response.trim();
        if (cleaned.startsWith("```")) cleaned = FENCE_CLOSE.matcher(FENCE_OPEN.matcher(cleaned).replaceAll("")).replaceAll("").trim();
        return cleaned;
    }

    /**
     * The answer as JSON: the cleaned text itself, else the first complete JSON value inside the raw answer (a model that adds a sentence
     * or puts its fence mid-text); null when there is none (or it is truncated).
     */
    static com.google.gson.JsonElement parseOrExtract(String cleaned, String raw) {
        try {
            return com.google.gson.JsonParser.parseString(cleaned);
        } catch (RuntimeException notJson) {
            String inner = Ellithium.core.ai.internal.LlmJson.extract(raw);
            if (inner == null || inner.equals(cleaned)) return null;
            try {
                return com.google.gson.JsonParser.parseString(inner);
            } catch (RuntimeException stillNot) {
                return null;
            }
        }
    }

    static List<HealingResult> parseMultiCandidateResponse(String response) {
        return parseMultiCandidateOutcome(response).candidates();
    }

    /**
     * Strict Tier-3 parsing. A {@code {"decision": ...}} answer is accepted only as SELECT with a candidateIndex in [1, shortlistSize] or as
     * ABSTAIN; anything else (missing / out-of-range index, unknown decision) is treated as abstention. When {@code shortlistOnly} is set,
     * legacy {@code candidates} answers keep only entries that name an in-range shortlist index, and any free-form locator they carry is
     * dropped, so every accepted answer resolves to a harvested candidate.
     */
    static ParseOutcome parseTier3Outcome(String response, int shortlistSize, boolean shortlistOnly) {
        if (response == null || response.isBlank()) return new ParseOutcome(new ArrayList<>(), false, false);
        String cleaned = stripFence(response);
        try {
            com.google.gson.JsonElement root = parseOrExtract(cleaned, response);
            if (root != null && root.isJsonObject() && root.getAsJsonObject().has("decision")) {
                com.google.gson.JsonObject o = root.getAsJsonObject();
                String decision = o.get("decision").isJsonNull() ? "" : o.get("decision").getAsString().trim().toUpperCase(java.util.Locale.ROOT);
                String reason = o.has("reason") && !o.get("reason").isJsonNull() ? o.get("reason").getAsString() : "";
                int best = o.has("bestCandidateIndex") ? parseCandidateIndex(o.get("bestCandidateIndex")) : -1;
                if (best < 1 || (shortlistSize > 0 && best > shortlistSize)) best = -1;
                double conf = Double.NaN;
                if (o.has("confidence") && !o.get("confidence").isJsonNull()) {
                    try { conf = o.get("confidence").getAsDouble(); } catch (Exception ignored) { }
                    if (!(conf >= 0.0 && conf <= 1.0)) conf = Double.NaN;
                }
                if ("ABSTAIN".equals(decision)) return new ParseOutcome(new ArrayList<>(), true, true, best, conf, reason);
                int idx = o.has("candidateIndex") ? parseCandidateIndex(o.get("candidateIndex")) : -1;
                if ("SELECT".equals(decision) && idx < 1 && best >= 1) idx = best;   // v4: a SELECT that only filled the second head
                if ("SELECT".equals(decision) && idx >= 1 && (shortlistSize <= 0 || idx <= shortlistSize)) {
                    List<HealingResult> one = new ArrayList<>();
                    // the model's own confidence, so the configured floor decides; a missing or invalid value never reaches a floor
                    one.add(new HealingResult("", Double.isNaN(conf) ? 0.0 : conf, reason, idx));
                    return new ParseOutcome(one, true, false, best >= 1 ? best : idx, conf, reason);
                }
                Reporter.log("[TIER 3] rejected decision (" + decision + ", candidateIndex=" + idx + ", shortlist=" + shortlistSize
                        + ") -> abstaining", LogLevel.DEBUG);
                return new ParseOutcome(new ArrayList<>(), true, true, best, conf, reason);
            }
        } catch (Exception ignored) {
            // fall through to the legacy parser
        }
        ParseOutcome legacy = parseMultiCandidateOutcome(response);
        if (!shortlistOnly) return legacy;
        List<HealingResult> kept = new ArrayList<>();
        for (HealingResult r : legacy.candidates()) {
            int idx = r.getCandidateIndex();
            if (r.hasCandidateIndex() && idx >= 1 && (shortlistSize <= 0 || idx <= shortlistSize))
                kept.add(new HealingResult("", r.getConfidence(), r.getReasoning(), idx));
        }
        return new ParseOutcome(kept, legacy.validStructure(), kept.isEmpty() || legacy.explicitAbstention());
    }

    static ParseOutcome parseMultiCandidateOutcome(String response) {
        List<HealingResult> results = new ArrayList<>();
        if (response == null || response.trim().isEmpty()) {
            return new ParseOutcome(results, false, false);
        }

        String cleaned = stripFence(response);

        try {
            com.google.gson.JsonElement root = parseOrExtract(cleaned, response);

            if (root == null) {
                return new ParseOutcome(results, false, false);
            } else if (root.isJsonObject()) {
                com.google.gson.JsonObject obj = root.getAsJsonObject();

                if (obj.has("candidates") && obj.get("candidates").isJsonArray()) {
                    com.google.gson.JsonArray arr = obj.getAsJsonArray("candidates");
                    boolean anyPositiveConf = false;
                    for (com.google.gson.JsonElement el : arr) {
                        if (!el.isJsonObject()) continue;
                        HealingResult r = parseSingleCandidate(el.getAsJsonObject());
                        if (r != null) {
                            results.add(r);
                            if (r.getConfidence() > 0.0) anyPositiveConf = true;
                        }
                    }
                    boolean abstained = results.isEmpty() || !anyPositiveConf;
                    return new ParseOutcome(results, true, abstained);
                } else if (obj.has("locator") || obj.has("candidate_index") || obj.has("index")) {
                    HealingResult r = parseSingleCandidate(obj);
                    if (r != null) results.add(r);
                    boolean abstained = results.isEmpty() || r.getConfidence() <= 0.0;
                    return new ParseOutcome(results, true, abstained);
                } else {
                    return new ParseOutcome(results, false, false);
                }
            } else if (root.isJsonArray()) {
                boolean anyPositiveConf = false;
                for (com.google.gson.JsonElement el : root.getAsJsonArray()) {
                    if (!el.isJsonObject()) continue;
                    HealingResult r = parseSingleCandidate(el.getAsJsonObject());
                    if (r != null) {
                        results.add(r);
                        if (r.getConfidence() > 0.0) anyPositiveConf = true;
                    }
                }
                boolean abstained = results.isEmpty() || !anyPositiveConf;
                return new ParseOutcome(results, true, abstained);
            }
        } catch (Exception e) {
            Reporter.log("Failed to parse AI healing response: " + e.getMessage(), LogLevel.ERROR);
        }
        return new ParseOutcome(results, false, false);
    }

    private static int parseCandidateIndex(com.google.gson.JsonElement el) {
        if (el == null || el.isJsonNull()) return -1;
        if (el.isJsonPrimitive()) {
            var p = el.getAsJsonPrimitive();
            if (p.isNumber()) {
                // only a whole number names a candidate: 2.7 or 1e12 is not an index (getAsInt would truncate / overflow it)
                double d = p.getAsDouble();
                return (d == Math.rint(d) && d >= 0 && d <= 999) ? (int) d : -1;
            }
            if (p.isString()) {
                String raw = p.getAsString().trim();
                if (raw.matches("\\[?\\d{1,3}\\]?")) {
                    return Integer.parseInt(raw.replaceAll("[\\[\\]]", ""));
                }
            }
        }
        return -1;
    }

    static HealingResult parseSingleCandidate(com.google.gson.JsonObject json) {
        try {
            int candidateIndex = -1;
            if (json.has("candidate_index") && !json.get("candidate_index").isJsonNull()) {
                candidateIndex = parseCandidateIndex(json.get("candidate_index"));
            } else if (json.has("index") && !json.get("index").isJsonNull()) {
                candidateIndex = parseCandidateIndex(json.get("index"));
            }
            String locator = (json.has("locator") && !json.get("locator").isJsonNull())
                    ? json.get("locator").getAsString()
                    : "";
            if (candidateIndex < 1 && !locator.isBlank()) {
                String trimmed = locator.trim();
                if (trimmed.matches("\\[?\\d{1,2}\\]?")) {
                    candidateIndex = Integer.parseInt(trimmed.replaceAll("[\\[\\]]", ""));
                }
            }
            if (locator.isBlank() && candidateIndex < 1) {
                return null;
            }
            double confidence = json.has("confidence") && !json.get("confidence").isJsonNull()
                    ? json.get("confidence").getAsDouble() : 0.5;
            String reasoning = json.has("reasoning") && !json.get("reasoning").isJsonNull()
                    ? json.get("reasoning").getAsString() : "";
            return new HealingResult(locator, confidence, reasoning, candidateIndex);
        } catch (Exception e) {
            return null;
        }
    }

    private static final java.util.List<java.util.Map.Entry<String, java.util.function.Function<String, By>>> BY_PREFIX_PARSERS = java.util.List.of(
            java.util.Map.entry("By.id", By::id),
            java.util.Map.entry("By.cssSelector", By::cssSelector),
            java.util.Map.entry("By.xpath", By::xpath),
            java.util.Map.entry("By.name", By::name),
            java.util.Map.entry("By.className", By::className),
            java.util.Map.entry("By.linkText", By::linkText),
            java.util.Map.entry("By.partialLinkText", By::partialLinkText),
            java.util.Map.entry("By.tagName", By::tagName),
            java.util.Map.entry("AppiumBy.accessibilityId", AppiumBy::accessibilityId),
            java.util.Map.entry("AppiumBy.androidUIAutomator", AppiumBy::androidUIAutomator),
            java.util.Map.entry("AppiumBy.androidViewTag", AppiumBy::androidViewTag),
            java.util.Map.entry("AppiumBy.androidDataMatcher", AppiumBy::androidDataMatcher),
            java.util.Map.entry("AppiumBy.iOSClassChain", AppiumBy::iOSClassChain),
            java.util.Map.entry("AppiumBy.iOSNsPredicateString", AppiumBy::iOSNsPredicateString),
            java.util.Map.entry("AppiumBy.image", AppiumBy::image),
            java.util.Map.entry("AppiumBy.custom", AppiumBy::custom)
    );

    static By parseByFromExpression(String expression) {
        if (expression == null || expression.isBlank()) return null;
        String trimmed = expression.trim();
        try {
            for (var entry : BY_PREFIX_PARSERS) {
                String prefix = entry.getKey();
                if (!trimmed.startsWith(prefix)) continue;
                String rest = trimmed.substring(prefix.length()).stripLeading();
                String val = null;
                if (rest.startsWith("(")) {
                    val = extractValue(trimmed);
                } else if (rest.startsWith(":")) {
                    val = extractColonValue(rest.substring(1));
                }
                if (val == null || val.isEmpty()) return null;
                if ("By.xpath".equals(prefix)) {
                    val = normalizeSvgXPath(val);
                }
                return entry.getValue().apply(val);
            }
        } catch (Exception e) {
            Reporter.log("Failed to parse By expression: " + expression, LogLevel.ERROR);
        }
        return null;
    }

    private static String extractColonValue(String afterColon) {
        if (afterColon == null) return "";
        String inner = afterColon.trim();
        if (inner.length() >= 2) {
            char q = inner.charAt(0);
            if ((q == '"' || q == '\'') && inner.charAt(inner.length() - 1) == q) {
                return unescapeJava(inner.substring(1, inner.length() - 1));
            }
        }
        return inner;
    }

    static String extractValue(String expression) {
        int open = expression.indexOf('(');
        int close = expression.lastIndexOf(')');
        if (open < 0 || close <= open) return "";
        String inner = expression.substring(open + 1, close).trim();
        if (inner.length() >= 2) {
            char q = inner.charAt(0);
            if ((q == '"' || q == '\'') && inner.charAt(inner.length() - 1) == q) {
                return unescapeJava(inner.substring(1, inner.length() - 1));
            }
        }
        return inner;
    }

    /**
     * Inverse of the escaping used to build a Java string literal (see
     * {@code AISelfHealer#escapeJava}). The LLM returns locator expressions as literal Java source
     * (e.g. {@code By.xpath("//div[@id=\"x\"]")}); without unescaping, the literal {@code \"} stays
     * in the parsed value and produces an XPath/CSS string that differs from what the model intended.
     */
    private static String unescapeJava(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case '"'  -> { out.append('"');  i++; }
                    case '\'' -> { out.append('\''); i++; }
                    case '\\' -> { out.append('\\'); i++; }
                    case 'n'  -> { out.append('\n'); i++; }
                    case 'r'  -> { out.append('\r'); i++; }
                    case 't'  -> { out.append('\t'); i++; }
                    default   -> out.append(c);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static final java.util.regex.Pattern SVG_TAG_STEP_PATTERN =
            java.util.regex.Pattern.compile("(/+)(svg|path|g|circle|rect|polygon|polyline|line|use|ellipse|tspan|textPath)(?=$|/|\\[)");

    /**
     * Rewrites un-namespaced SVG element steps (e.g. {@code //figure/svg} -> {@code //figure/*[local-name()='svg']})
     * outside quoted XPath string literals so HTML5 SVG nodes resolve cleanly in W3C WebDriver.
     */
    static String normalizeSvgXPath(String xpath) {
        if (xpath == null || xpath.isEmpty()) return xpath;
        StringBuilder out = new StringBuilder(xpath.length() + 24);
        int len = xpath.length();
        int segStart = 0;
        char activeQuote = 0;
        for (int i = 0; i < len; i++) {
            char c = xpath.charAt(i);
            if (activeQuote == 0) {
                if (c == '\'' || c == '"') {
                    appendSvgNormalizedSegment(out, xpath.substring(segStart, i));
                    activeQuote = c;
                    segStart = i;
                }
            } else if (c == activeQuote) {
                out.append(xpath, segStart, i + 1);
                activeQuote = 0;
                segStart = i + 1;
            }
        }
        if (segStart < len) {
            String tail = xpath.substring(segStart);
            if (activeQuote == 0) {
                appendSvgNormalizedSegment(out, tail);
            } else {
                out.append(tail);
            }
        }
        return out.toString();
    }

    private static void appendSvgNormalizedSegment(StringBuilder out, String segment) {
        if (segment.isEmpty()) return;
        java.util.regex.Matcher m = SVG_TAG_STEP_PATTERN.matcher(segment);
        while (m.find()) {
            int start = m.start();
            if (start > 0 && segment.charAt(start - 1) == ':') continue;
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    m.group(1) + "*[local-name()='" + m.group(2) + "']"));
        }
        m.appendTail(out);
    }

}

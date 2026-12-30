package Ellithium.core.ai.models;

import org.openqa.selenium.By;
import org.openqa.selenium.WebElement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Cross-tier candidate handoff for one heal operation. Earlier tiers append the near-miss
 * candidates they had to abstain on (a token-vote tie, a below-threshold DOM-scan best, a mutation
 * that resolved but failed cross-validation); later tiers read the shortlist and score it FIRST —
 * a relative comparison between 2–3 finalists is both cheaper and more reliable than a page-wide
 * ranking against an absolute threshold.
 *
 * <p>Shortlist entries are ADVISORY: a later tier considers them first but never auto-accepts one —
 * earlier-tier evidence is literal-token evidence and must not become a semantic prior. Candidates
 * carry an optional reconstructed locator so a later tier can re-resolve an element that went
 * stale between tiers. One instance per heal operation, single-threaded; capped so a later tier's
 * shortlist pass stays O(1).
 */
public final class HealingHints {

    /** Max WebElement-backed shortlist entries retained for prompt display. */
    private static final int MAX_HINTS = 5;
    /** Max lightweight V8-pool hint entries retained before Tier 2 pruning. */
    private static final int MAX_POOL_HINTS = 160;
    /** Size of the Tier-3 shortlist (the multi-view quota shortlist of the scored pool). */
    static final int MAX_TIER2_TOP = 15;   // the Tier-3 shortlist (10-15 candidates when the pool has them)

    /**
     * Compact, attribute-complete summary of a Tier 2 shortlist finalist produced
     * immediately before Tier 2 abstains, so Tier 3 receives real candidate features
     * and scores instead of {@code "(element) [score 0.00]"}.
     */
    public record Tier2Candidate(
            int rank,
            int poolIdx,
            String tag,
            String locatorHint,
            String text,
            String id,
            String name,
            String href,
            String ariaLabel,
            String keyClasses,
            String landmark,
            String neighborText,
            String nearestHeading,
            String parentTag,
            double s1,
            double cos,
            double fused,
            java.util.Map<String, Object> attrs
    ) {
        /** Compatibility constructor for callers that predate the separate structured context fields. */
        public Tier2Candidate(int rank, int poolIdx, String tag, String locatorHint, String text, String id, String name,
                              String href, String ariaLabel, String keyClasses, String landmark, double s1, double cos,
                              double fused, java.util.Map<String, Object> attrs) {
            this(rank, poolIdx, tag, locatorHint, text, id, name, href, ariaLabel, keyClasses, landmark, "", "", "", s1, cos, fused, attrs);
        }

        public String toPromptLine() {
            StringBuilder sb = new StringBuilder();
            String safeTag = (tag != null && !tag.isBlank()) ? tag : "el";
            sb.append('[').append(rank).append("] <").append(safeTag).append('>');
            String resolvedRole = inferRoleForPrompt(safeTag, attrs);
            if (!resolvedRole.isEmpty()) {
                sb.append(" role=\"").append(resolvedRole).append('"');
            }
            boolean locMatchesId = id != null && !id.isBlank() && ("By.id: " + id).equals(locatorHint);
            boolean locMatchesName = name != null && !name.isBlank() && ("By.name: " + name).equals(locatorHint);
            if (locatorHint != null && !locatorHint.isBlank()) {
                sb.append(" loc=\"").append(locatorHint).append('"');
            }
            if (text != null && !text.isBlank()) {
                String t = text.length() > 70 ? text.substring(0, 67) + "..." : text;
                sb.append(" text=\"").append(t).append('"');
            }
            if (id != null && !id.isBlank() && !locMatchesId) {
                sb.append(" id=\"").append(id).append('"');
            }
            if (name != null && !name.isBlank() && !locMatchesName) {
                sb.append(" name=\"").append(name).append('"');
            }
            if (href != null && !href.isBlank()) {
                String ch = cleanHref(href);
                if (ch.length() > 60) ch = ch.substring(0, 57) + "...";
                if (!ch.isEmpty()) sb.append(" href=\"").append(ch).append('"');
            }
            if (ariaLabel != null && !ariaLabel.isBlank()) {
                String ar = ariaLabel.length() > 60 ? ariaLabel.substring(0, 57) + "..." : ariaLabel;
                sb.append(" aria=\"").append(ar).append('"');
            }
            // the accessible name and states the local tiers saw (shared accessibility module), when the name adds to text / aria
            String axName = structStr(attrs, "axn");
            if (!axName.isEmpty() && !axName.equalsIgnoreCase(text == null ? "" : text.trim())
                    && !axName.equalsIgnoreCase(ariaLabel == null ? "" : ariaLabel.trim())) {
                sb.append(" accname=\"").append(axName.length() > 60 ? axName.substring(0, 57) + "..." : axName).append('"');
            }
            String axStates = structStr(attrs, "axs");
            if (!axStates.isEmpty()) sb.append(" state=\"").append(axStates).append('"');
            if (keyClasses != null && !keyClasses.isBlank()) {
                String kc = keyClasses.length() > 45 ? keyClasses.substring(0, 42) + "..." : keyClasses;
                sb.append(" class=\"").append(kc).append('"');
            }
            // Prompt text unchanged from Prompt v2: the single "landmark" slot falls back to neighbor text / parent tag.
            String lm = (landmark != null && !landmark.isBlank()) ? landmark
                    : (neighborText != null && !neighborText.isBlank()) ? neighborText
                    : (parentTag != null && !parentTag.isBlank()) ? parentTag : "";
            if (!lm.isBlank()) {
                sb.append(" landmark=\"").append(lm).append('"');
            }
            // local evidence for the model (Tier-1 attribute/structure match, Tier-2 semantic similarity, fused score)
            StringBuilder scores = new StringBuilder();
            if (!Double.isNaN(s1)) scores.append(String.format(java.util.Locale.ROOT, "s1=%.3f", s1));
            if (!Double.isNaN(cos)) scores.append(scores.length() > 0 ? " " : "").append(String.format(java.util.Locale.ROOT, "cos=%.3f", cos));
            if (!Double.isNaN(fused)) scores.append(scores.length() > 0 ? " " : "").append(String.format(java.util.Locale.ROOT, "fused=%.3f", fused));
            if (scores.length() > 0) sb.append(" | ").append(scores);
            return sb.toString();
        }

        /** Explicit role, else the computed role of the shared accessibility module, else (candidates without it) a tag-based guess. */
        private static String inferRoleForPrompt(String tag, java.util.Map<String, Object> attrs) {
            String explicit = firstNonBlank(attrs, "role");
            if (!explicit.isEmpty()) return explicit.toLowerCase(java.util.Locale.ROOT);
            String computed = structStr(attrs, "axr");
            if (!computed.isEmpty() && !"none".equals(computed)) return computed;
            String t = tag != null ? tag.trim().toLowerCase(java.util.Locale.ROOT) : "";
            String type = firstNonBlank(attrs, "type").toLowerCase(java.util.Locale.ROOT);
            return switch (t) {
                case "a" -> "link";
                case "button" -> "button";
                case "select" -> "combobox";
                case "textarea" -> "textbox";
                case "input" -> switch (type) {
                    case "checkbox" -> "checkbox";
                    case "radio" -> "radio";
                    case "submit", "button", "reset", "image" -> "button";
                    case "search" -> "searchbox";
                    default -> "textbox";
                };
                case "img" -> "img";
                case "h1", "h2", "h3", "h4", "h5", "h6" -> "heading";
                default -> "";
            };
        }
    }

    private java.util.List<Tier2Candidate> tier2TopCandidates = java.util.Collections.emptyList();

    public void setTier2TopCandidates(java.util.List<Tier2Candidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            this.tier2TopCandidates = java.util.Collections.emptyList();
            return;
        }
        int limit = Math.min(MAX_TIER2_TOP, candidates.size());
        this.tier2TopCandidates = java.util.Collections.unmodifiableList(
                new java.util.ArrayList<>(candidates.subList(0, limit)));
    }

    public java.util.List<Tier2Candidate> getTier2TopCandidates() {
        return tier2TopCandidates;
    }

    public String describeTier2TopCandidates() {
        if (tier2TopCandidates == null || tier2TopCandidates.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Tier2Candidate c : tier2TopCandidates) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(c.toPromptLine());
        }
        return sb.toString();
    }

    /**
     * @param element a live element reference at the time the hint was added — Tier-3 today only
     *                 consumes {@link #describe()} (a string), never this reference directly, so a
     *                 future consumer that dereferences {@code element} after other tiers have run
     *                 must handle it possibly having gone stale (the DOM may have changed between
     *                 the tier that added the hint and the tier that reads it).
     */
    public record CandidateHint(WebElement element, By locator, double score,
                                String evidence, int sourceTier, int poolIdx,
                                java.util.Map<String, Object> attrs) {
        public CandidateHint(WebElement element, By locator, double score,
                            String evidence, int sourceTier) {
            this(element, locator, score, evidence, sourceTier, -1, null);
        }
    }

    private final List<CandidateHint> shortlist = new ArrayList<>();
    private boolean fromV8Pool = false;
    /** P(the returned element is the target) from the warm-baseline Bayes gate of the latest Tier-2 decision; NaN when it did not run */
    private double tier2Posterior = Double.NaN;

    public void setTier2Posterior(double p) { this.tier2Posterior = p; }

    private int tier2PoolSize = -1;

    /** Number of candidates Tier 2 scored in its last pool (-1 = Tier 2 did not score one). */
    public int getTier2PoolSize() { return tier2PoolSize; }
    public void setTier2PoolSize(int n) { this.tier2PoolSize = n; }

    public double getTier2Posterior() { return tier2Posterior; }

    /** Number of cross-tier shortlist hints (used when no Tier-2 top-candidate list was recorded). */
    public int shortlistSize() { return Math.min(MAX_TIER2_TOP, shortlist.size()); }
    private boolean forceBroadPool = false;

    public void setFromV8Pool(boolean fromV8Pool) {
        this.fromV8Pool = fromV8Pool;
    }

    public boolean isFromV8Pool() {
        return fromV8Pool;
    }

    public void setForceBroadPool(boolean forceBroadPool) {
        this.forceBroadPool = forceBroadPool;
    }

    public boolean isForceBroadPool() {
        return forceBroadPool;
    }

    /** Clears Pass-1 shortlist entries before executing the single broad ANY action-pool retry. */
    public void resetForBroadPoolRetry() {
        tier2PoolSize = -1;
        shortlist.clear();
        fromV8Pool = false;
        tier2TopCandidates = Collections.emptyList();
        tier2Posterior = Double.NaN;
    }

    /** Appends a candidate; silently ignored once the cap is reached or when {@code element} is null. */
    public void add(WebElement element, By locator, double score, String evidence, int sourceTier) {
        if (element == null || shortlist.size() >= MAX_HINTS) return;
        for (CandidateHint existing : shortlist) {
            if (existing.element() != null && existing.element().equals(element)) return;
        }
        shortlist.add(new CandidateHint(element, locator, score, evidence, sourceTier, -1, null));
    }

    /** Appends a candidate directly from V8 harvested pool attributes without triggering WebDriver round-trips. */
    public void add(int poolIdx, java.util.Map<String, Object> attrs, By locator, double score, String evidence, int sourceTier) {
        if (shortlist.size() >= MAX_POOL_HINTS) return;
        if (poolIdx >= 0) {
            for (CandidateHint existing : shortlist) {
                if (existing.poolIdx() == poolIdx) return;
            }
        }
        By resolvedLocator = (locator != null) ? locator : compactLocatorFromAttrs(attrs);
        shortlist.add(new CandidateHint(null, resolvedLocator, score, evidence, sourceTier, poolIdx, attrs));
    }

    public List<CandidateHint> shortlist() {
        return Collections.unmodifiableList(shortlist);
    }

    public boolean isEmpty() {
        return shortlist.isEmpty() && (tier2TopCandidates == null || tier2TopCandidates.isEmpty());
    }

    public int size() {
        return !shortlist.isEmpty()
                ? shortlist.size()
                : (tier2TopCandidates != null ? tier2TopCandidates.size() : 0);
    }

    private static final String[] TEST_ID_ATTR_KEYS = {
            "data-testid", "data-test", "data-cy", "data-qa", "testid", "data_testid"
    };

    /** Builds a zero-round-trip compact locator from harvested V8 attributes when available. */
    public static By compactLocatorFromAttrs(java.util.Map<String, Object> attrs) {
        if (attrs == null || attrs.isEmpty()) return null;
        String id = attrStr(attrs, "id");
        if (!id.isEmpty() && !CONTAINS_WHITESPACE.matcher(id).matches()) {
            return By.id(id);
        }
        for (String testIdKey : TEST_ID_ATTR_KEYS) {
            String testId = attrStr(attrs, testIdKey);
            if (!testId.isEmpty()) {
                return By.cssSelector("[" + testIdKey + "='" + escapeCssAttr(testId) + "']");
            }
        }
        String name = attrStr(attrs, "name");
        if (!name.isEmpty()) {
            return By.name(name);
        }
        String tag = firstNonBlank(attrs, "tag", "tagName");
        String href = cleanHrefForSelector(firstNonBlank(attrs, "href"));
        if ("a".equalsIgnoreCase(tag) && !href.isEmpty()) {
            return By.cssSelector("a[href*='" + escapeCssAttr(href) + "']");
        }
        String aria = firstNonBlank(attrs, "aria", "aria-label", "ariaLabel");
        if (!aria.isEmpty() && aria.length() <= 60) {
            String t = tag.isEmpty() ? "*" : tag.toLowerCase(java.util.Locale.ROOT);
            return By.cssSelector(t + "[aria-label='" + escapeCssAttr(aria) + "']");
        }
        String idxpath = firstNonBlank(attrs, "idxpath", "idXPath", "xpath");
        if (!idxpath.isEmpty() && (idxpath.startsWith("/") || idxpath.startsWith("("))) {
            return By.xpath(idxpath);
        }
        if (!tag.isEmpty()) {
            String cls = cleanKeyClasses(firstNonBlank(attrs, "class", "className"));
            if (!cls.isEmpty()) {
                String firstCls = WHITESPACE_RUN.split(cls)[0];
                if (CSS_CLASS_TOKEN.matcher(firstCls).matches()) {
                    return By.cssSelector(tag.toLowerCase(java.util.Locale.ROOT) + "." + firstCls);
                }
            }
        }
        return null;
    }

    /** A string value of the candidate's structural signature ({@code struct}), trimmed; "" when absent. */
    static String structStr(java.util.Map<String, Object> attrs, String key) {
        if (attrs == null || !(attrs.get("struct") instanceof java.util.Map<?, ?> st) || !(st.get(key) instanceof String v)) return "";
        return v.trim();
    }

    // compiled once: these run for every pool hint (up to 160 per heal); same regexes as the former String calls
    private static final java.util.regex.Pattern CONTAINS_WHITESPACE = java.util.regex.Pattern.compile(".*\\s.*");
    private static final java.util.regex.Pattern WHITESPACE_RUN = java.util.regex.Pattern.compile("\\s+");
    private static final java.util.regex.Pattern CSS_CLASS_TOKEN = java.util.regex.Pattern.compile("[A-Za-z_-][A-Za-z0-9_-]*");

    public static String firstNonBlank(java.util.Map<String, Object> attrs, String... keys) {
        if (attrs == null || keys == null) return "";
        for (String key : keys) {
            String v = attrStr(attrs, key);
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    public static String cleanHrefForSelector(String rawHref) {
        if (rawHref == null) return "";
        String s = rawHref.trim();
        if (s.isEmpty() || s.startsWith("javascript:") || "#".equals(s)) return "";
        if (s.endsWith("...")) {
            s = s.substring(0, s.length() - 3).trim();
        }
        if (s.length() > 110) {
            int q = s.indexOf('?');
            if (q > 8 && q < 110) {
                s = s.substring(0, q);
            } else {
                s = s.substring(0, 110);
            }
        }
        return s;
    }

    public static String cleanHref(String rawHref) {
        if (rawHref == null) return "";
        String s = rawHref.trim();
        if (s.isEmpty() || s.startsWith("javascript:")) return "";
        if (s.length() > 110) {
            int q = s.indexOf('?');
            if (q > 8 && q < 110) {
                s = s.substring(0, q);
            } else {
                s = s.substring(0, 107) + "...";
            }
        }
        return s;
    }

    public static String cleanKeyClasses(String rawClass) {
        if (rawClass == null) return "";
        String s = WHITESPACE_RUN.matcher(rawClass.trim()).replaceAll(" ");
        if (s.length() <= 90) return s;
        StringBuilder out = new StringBuilder();
        for (String tok : s.split(" ")) {
            if (tok.isEmpty()) continue;
            if (out.length() + tok.length() + 1 > 90) break;
            if (out.length() > 0) out.append(' ');
            out.append(tok);
        }
        return out.length() > 0 ? out.toString() : s.substring(0, 90);
    }

    private static String attrStr(java.util.Map<String, Object> attrs, String key) {
        if (attrs == null || key == null) return "";
        Object val = attrs.get(key);
        return val != null ? String.valueOf(val).trim() : "";
    }

    private static String escapeCssAttr(String v) {
        return v.replace("\\", "\\\\").replace("'", "\\'");
    }

    /** Compact description for reporting and LLM prompt context. */
    public String describe() {
        if (tier2TopCandidates != null && !tier2TopCandidates.isEmpty()) {
            return describeTier2TopCandidates();
        }
        if (shortlist.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(MAX_TIER2_TOP, shortlist.size());
        for (int i = 0; i < limit; i++) {
            CandidateHint h = shortlist.get(i);
            if (sb.length() > 0) sb.append(" | ");
            if (h.attrs() != null && !h.attrs().isEmpty()) {
                String tag = firstNonBlank(h.attrs(), "tag", "tagName");
                String txt = firstNonBlank(h.attrs(), "text", "innerText", "value");
                if (txt.length() > 60) txt = txt.substring(0, 57) + "...";
                String id = attrStr(h.attrs(), "id");
                String landmark = firstNonBlank(h.attrs(), "landmark", "neighbor_text", "parent-tag", "idxpath");
                if (landmark.length() > 60) landmark = landmark.substring(0, 57) + "...";
                sb.append("[").append(i + 1).append("] <").append(tag.isEmpty() ? "el" : tag).append('>');
                if (h.locator() != null) sb.append(" loc=\"").append(h.locator()).append('"');
                if (!txt.isEmpty()) sb.append(" text=\"").append(txt).append('"');
                if (!id.isEmpty()) sb.append(" id=\"").append(id).append('"');
                if (!landmark.isEmpty()) sb.append(" landmark=\"").append(landmark).append('"');
                sb.append(" [tier ").append(h.sourceTier())
                  .append(", ").append(h.evidence())
                  .append(", score ").append(String.format(java.util.Locale.ROOT, "%.2f", h.score()))
                  .append(']');
            } else {
                sb.append(h.locator() != null ? h.locator() : "(element)")
                  .append(" [tier ").append(h.sourceTier())
                  .append(", ").append(h.evidence())
                  .append(", score ").append(String.format(java.util.Locale.ROOT, "%.2f", h.score()))
                  .append("]");
            }
        }
        return sb.toString();
    }
}

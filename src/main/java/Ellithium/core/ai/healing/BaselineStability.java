package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * Per-locator field stability learned from the stored fingerprint history.
 *
 * <p>A content field is <i>volatile</i> when at least two history entries carry non-empty, normalized
 * (trimmed, whitespace-collapsed, lower-cased) values that differ. Content-rotating elements (carousel items,
 * teasers, featured cards, regenerated ids) show exactly this pattern, and healing against the latest value of
 * such a field trusts content that has already rotated away. The stabilized view of the latest fingerprint drops
 * volatile content fields so they neither feed query building nor scoring.</p>
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Fewer than two history entries, or no volatile field: the ORIGINAL objects are returned (strict no-op).</li>
 *   <li>Structural fields (tag, landmark, form, path / slot / child index, grid anchors, role, type, duplicate
 *       count / ordinal) and deliberate locator hooks (name, data-* test attributes) are never touched.</li>
 *   <li>If dropping would leave no discriminating content or identity, the original latest fingerprint is kept.</li>
 *   <li>Older history entries are kept unchanged, so the multi-fingerprint max scoring still applies.</li>
 * </ul>
 */
final class BaselineStability {

    private static final Gson GSON = new Gson();

    /**
     * Content fields dropped as a whole when volatile (JSON field name, accessor). {@code value} is included because
     * an input's value is test data that changes between captures; {@code href} is compared after removing opaque
     * query keys so per-session tokens alone never mark a link as rotating.
     */
    private static final List<Field> WHOLE_FIELDS = List.of(
            new Field("text", ElementFingerprint::getText),
            new Field("ariaLabel", ElementFingerprint::getAriaLabel),
            new Field("title", ElementFingerprint::getTitle),
            new Field("alt", ElementFingerprint::getAlt),
            new Field("value", ElementFingerprint::getValue),
            new Field("placeholder", ElementFingerprint::getPlaceholder),
            new Field("neighborText", ElementFingerprint::getNeighborText),
            new Field("nearestHeading", ElementFingerprint::getNearestHeading),
            new Field("ancestorLabel", ElementFingerprint::getAncestorLabel),
            new Field("href", fp -> fp.getHref() == null ? null : ElementFingerprint.sanitizeUrlQuery(fp.getHref())),
            new Field("id", ElementFingerprint::getId));

    /**
     * Class fields reduced to the tokens shared by every non-empty entry (state toggles and regenerated hashed
     * classes disappear, stable semantic tokens survive); dropped when nothing is shared.
     */
    private static final List<Field> TOKEN_FIELDS = List.of(
            new Field("className", ElementFingerprint::getClassName),
            new Field("rareClasses", ElementFingerprint::getRareClasses));

    private record Field(String json, Function<ElementFingerprint, String> getter) {}

    /** Result: the latest fingerprint and history to heal against, plus what was learned. */
    record View(ElementFingerprint latest, List<ElementFingerprint> history, boolean rotating,
                List<String> volatileFields) {}

    private BaselineStability() {}

    /** Builds the healing view for a stored history (newest last). Null or empty history yields a null latest. */
    static View of(List<ElementFingerprint> history) {
        if (history == null || history.isEmpty()) return new View(null, history, false, List.of());
        ElementFingerprint latest = history.getLast();
        if (history.size() < 2 || latest == null) return new View(latest, history, false, List.of());
        try {
            List<String> volatileFields = new ArrayList<>();
            for (Field f : WHOLE_FIELDS) {
                if (isVolatile(history, f, false)) volatileFields.add(f.json());
            }
            for (Field f : TOKEN_FIELDS) {
                if (isVolatile(history, f, true)) volatileFields.add(f.json());
            }
            if (volatileFields.isEmpty()) return new View(latest, history, false, List.of());

            ElementFingerprint stabilized = stabilize(latest, history, volatileFields);
            if (stabilized == null || !hasDiscriminatingContent(stabilized)) {
                Reporter.log("BaselineStability: rotating fields " + volatileFields
                        + " detected but kept (dropping them would leave no discriminating identity)", LogLevel.DEBUG);
                return new View(latest, history, true, Collections.unmodifiableList(volatileFields));
            }
            List<ElementFingerprint> view = new ArrayList<>(history.subList(0, history.size() - 1));
            view.add(stabilized);
            Reporter.log("BaselineStability: rotating fields " + volatileFields + " across " + history.size()
                    + " history entries — healing against the stabilized baseline", LogLevel.DEBUG);
            return new View(stabilized, List.copyOf(view), true, Collections.unmodifiableList(volatileFields));
        } catch (RuntimeException e) {
            Reporter.log("BaselineStability: skipped (non-fatal): " + e.getMessage(), LogLevel.DEBUG);
            return new View(latest, history, false, List.of());
        }
    }

    // ──────────────────────── volatility ────────────────────────

    private static boolean isVolatile(List<ElementFingerprint> history, Field f, boolean tokens) {
        String first = null;
        for (ElementFingerprint fp : history) {
            if (fp == null) continue;
            String n = tokens ? tokenKey(f.getter().apply(fp)) : normalize(f.getter().apply(fp));
            if (n == null) continue;
            if (first == null) first = n;
            else if (!first.equals(n)) return true;
        }
        return false;
    }

    static String normalize(String s) {
        if (s == null) return null;
        String n = s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return n.isEmpty() ? null : n;
    }

    /** Order-insensitive normalized token key, so a reordered class list is not a change. */
    private static String tokenKey(String s) {
        Set<String> t = tokens(s);
        if (t.isEmpty()) return null;
        List<String> sorted = new ArrayList<>(t);
        Collections.sort(sorted);
        return String.join(" ", sorted);
    }

    private static Set<String> tokens(String s) {
        Set<String> out = new LinkedHashSet<>();
        String n = normalize(s);
        if (n == null) return out;
        Collections.addAll(out, n.split(" "));
        return out;
    }

    // ──────────────────────── stabilized copy ────────────────────────

    private static ElementFingerprint stabilize(ElementFingerprint latest, List<ElementFingerprint> history,
                                                List<String> volatileFields) {
        JsonElement tree = GSON.toJsonTree(latest);
        if (!tree.isJsonObject()) return null;
        JsonObject o = tree.getAsJsonObject();
        for (Field f : WHOLE_FIELDS) {
            if (!volatileFields.contains(f.json())) continue;
            o.remove(f.json());
            if ("id".equals(f.json()) && o.has("attrBag") && o.get("attrBag").isJsonObject()) {
                // the unified attribute channel mirrors the id; a rotating id must leave both
                o.getAsJsonObject("attrBag").remove("id");
            }
        }
        for (Field f : TOKEN_FIELDS) {
            if (!volatileFields.contains(f.json())) continue;
            String stable = sharedTokens(latest, history, f);
            if (stable == null) o.remove(f.json());
            else o.addProperty(f.json(), stable);
        }
        return GSON.fromJson(o, ElementFingerprint.class);
    }

    /** Tokens of the latest value (original spelling and order) present in every non-empty history value. */
    private static String sharedTokens(ElementFingerprint latest, List<ElementFingerprint> history, Field f) {
        String raw = f.getter().apply(latest);
        if (raw == null) return null;
        List<Set<String>> all = new ArrayList<>();
        for (ElementFingerprint fp : history) {
            if (fp == null) continue;
            Set<String> t = tokens(f.getter().apply(fp));
            if (!t.isEmpty()) all.add(t);
        }
        StringBuilder sb = new StringBuilder();
        for (String tok : raw.trim().split("\\s+")) {
            if (tok.isEmpty()) continue;
            String low = tok.toLowerCase(Locale.ROOT);
            boolean everywhere = true;
            for (Set<String> t : all) {
                if (!t.contains(low)) { everywhere = false; break; }
            }
            if (everywhere) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(tok);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * True when the fingerprint still carries content or identity beyond structure and class names; a class-only
     * fingerprint would match every same-styled sibling, which is worse than trusting the latest content.
     */
    static boolean hasDiscriminatingContent(ElementFingerprint fp) {
        return nonBlank(fp.getText()) || nonBlank(fp.getId()) || nonBlank(fp.getName())
                || nonBlank(fp.getDataTestId()) || nonBlank(fp.getDataTest()) || nonBlank(fp.getDataCy())
                || nonBlank(fp.getDataQa()) || nonBlank(fp.getResourceId()) || nonBlank(fp.getAccessibilityId())
                || nonBlank(fp.getContentDesc()) || nonBlank(fp.getAriaLabel()) || nonBlank(fp.getPlaceholder())
                || nonBlank(fp.getTitle()) || nonBlank(fp.getLabel()) || nonBlank(fp.getHref())
                || nonBlank(fp.getAlt()) || nonBlank(fp.getRowKey()) || nonBlank(fp.getColHeader())
                || (fp.getCustomDataAttrs() != null && !fp.getCustomDataAttrs().isEmpty())
                || !fp.bag().isEmpty();
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.isBlank();
    }
}

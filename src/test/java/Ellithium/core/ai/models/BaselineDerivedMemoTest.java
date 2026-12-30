package Ellithium.core.ai.models;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * The baseline-side values memoised on a fingerprint (auto-id check, normalised idXPath, word and rare-class token sets)
 * must never change a score: a fingerprint scored many times, and one whose fields changed after it was scored, must
 * score exactly like a fresh copy that never computed anything; the memo must not reach the serialised baseline.
 */
public class BaselineDerivedMemoTest {
    private static final Gson GSON = new Gson();
    private static final String[] WORDS = {"Save", "save", "Cancel", "Submit order", "Sign in", "Sign in to GitHub", "Settings",
            "Archive Settings", "Delete", "item 2", "Item 12", "  Next   page ", "Next\tpage", "userName", "user-name", "Email address",
            "Search", "", " ", "Total 1234", "btn-primary", "nav", "Home", "About us"};
    private static final String[] IDS = {"save-btn", "ember1234", "react-select-3-input", "user_name", "submit", "a1b2c3d4e5f6",
            "login", "field-17", "nav-home", "search", "", "mat-input-0"};
    private static final String[] CLASSES = {"btn btn-primary", "btn-primary large", "nav-link active", "form-control input-lg",
            "css-1x2y3z", "menu-item selected", "", "card-header", "toolbar-button primary"};
    private static final String[] XPATHS = {"//*[@id=\"main\"]/div[2]/button[1]", "id('main')/div[2]/button", "/html/body/footer/nav/a[3]",
            "//*[@id='form']/input[2]", "/html/body/header/nav/ul/li[2]/a", "", "//div[@id=\"x\"]/span"};
    private static final String[] TAGS = {"button", "input", "a", "div", "span", "select"};
    private static final String[] LANDMARKS = {"navigation", "main", "contentinfo", "banner", "", "form"};

    private static String pick(Random r, String[] a) { return a[r.nextInt(a.length)]; }

    private static JsonObject baselineJson(Random r) {
        JsonObject o = new JsonObject();
        if (r.nextBoolean()) o.addProperty("id", pick(r, IDS));
        if (r.nextBoolean()) o.addProperty("className", pick(r, CLASSES));
        if (r.nextBoolean()) o.addProperty("rareClasses", pick(r, CLASSES));
        if (r.nextBoolean()) o.addProperty("text", pick(r, WORDS));
        if (r.nextInt(3) == 0) o.addProperty("ariaLabel", pick(r, WORDS));
        if (r.nextInt(3) == 0) o.addProperty("placeholder", pick(r, WORDS));
        if (r.nextBoolean()) o.addProperty("neighborText", pick(r, WORDS) + " " + pick(r, WORDS));
        if (r.nextBoolean()) o.addProperty("idXPath", pick(r, XPATHS));
        if (r.nextInt(3) == 0) o.addProperty("alt", pick(r, WORDS));
        if (r.nextInt(3) == 0) o.addProperty("nearestHeading", pick(r, WORDS));
        if (r.nextInt(3) == 0) o.addProperty("ancestorLabel", pick(r, WORDS));
        if (r.nextInt(3) == 0) o.addProperty("landmark", pick(r, LANDMARKS));
        o.addProperty("tagName", pick(r, TAGS));
        return o;
    }

    private static Map<String, Object> candidate(Random r) {
        Map<String, Object> m = new HashMap<>();
        m.put("tag", pick(r, TAGS));
        if (r.nextBoolean()) m.put("id", pick(r, IDS));
        if (r.nextBoolean()) m.put("class", pick(r, CLASSES));
        if (r.nextBoolean()) m.put("rare_classes", pick(r, CLASSES));
        if (r.nextBoolean()) m.put("text", pick(r, WORDS));
        if (r.nextInt(3) == 0) m.put("aria-label", pick(r, WORDS));
        if (r.nextInt(3) == 0) m.put("placeholder", pick(r, WORDS));
        if (r.nextBoolean()) m.put("neighbor_text", pick(r, WORDS) + " " + pick(r, WORDS));
        if (r.nextBoolean()) m.put("idxpath", pick(r, XPATHS));
        if (r.nextInt(3) == 0) m.put("alt", pick(r, WORDS));
        if (r.nextInt(3) == 0) m.put("nearest-heading", pick(r, WORDS));
        if (r.nextInt(3) == 0) m.put("ancestor-label", pick(r, WORDS));
        if (r.nextInt(3) == 0) m.put("landmark", pick(r, LANDMARKS));
        if (r.nextInt(4) == 0) m.put("type", r.nextBoolean() ? "text" : "submit");
        return m;
    }

    private static void assertSameScores(ElementFingerprint used, ElementFingerprint fresh, Map<String, Object> c, String why) {
        Assert.assertEquals(used.scoreSimilarityDetailed(c, null), fresh.scoreSimilarityDetailed(c, null), why);
        Assert.assertEquals(used.contextFeatures(c), fresh.contextFeatures(c), why);
        Assert.assertEquals(ElementFingerprint.hasVisibleTextContradiction(used, c),
                ElementFingerprint.hasVisibleTextContradiction(fresh, c), why);
        Assert.assertEquals(ElementFingerprint.isRecycledAutoIdContradiction(used, c),
                ElementFingerprint.isRecycledAutoIdContradiction(fresh, c), why);
        Assert.assertEquals(ElementFingerprint.hasCorroboratingUniqueAttribute(used, c),
                ElementFingerprint.hasCorroboratingUniqueAttribute(fresh, c), why);
    }

    @Test
    public void memoisedScoresEqualFreshScores() {
        Random r = new Random(20261206L);
        for (int b = 0; b < 3_000; b++) {
            JsonObject json = baselineJson(r);
            ElementFingerprint used = GSON.fromJson(json, ElementFingerprint.class);
            for (int k = 0; k < 8; k++) {   // the same baseline against many candidates, as in a heal
                Map<String, Object> c = candidate(r);
                ElementFingerprint fresh = GSON.fromJson(json, ElementFingerprint.class);
                assertSameScores(used, fresh, c, "baseline " + json + " candidate " + c);
            }
            Assert.assertEquals(GSON.toJson(used), GSON.toJson(GSON.fromJson(json, ElementFingerprint.class)),
                    "memoised values never reach the serialised baseline");
        }
    }

    @Test
    public void changedFieldsAreRecomputed() {
        Random r = new Random(7L);
        for (int b = 0; b < 2_000; b++) {
            ElementFingerprint used = GSON.fromJson(baselineJson(r), ElementFingerprint.class);
            Map<String, Object> c = candidate(r);
            used.scoreSimilarityDetailed(c, null);   // warm every memo
            used.contextFeatures(c);
            used.setNeighborText(pick(r, WORDS));
            used.setIdXPath(pick(r, XPATHS));
            used.setRareClasses(pick(r, CLASSES));
            used.setAlt(pick(r, WORDS));
            ElementFingerprint fresh = GSON.fromJson(GSON.toJson(used), ElementFingerprint.class);
            assertSameScores(used, fresh, c, "after field changes: " + GSON.toJson(used) + " candidate " + c);
        }
    }
}

package Ellithium.core.ai.healing;

import Ellithium.core.ai.dom.CandidateAttributeBatcher;
import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.models.HealingHints;
import Ellithium.core.ai.internal.BrowserScripts;
import Ellithium.core.ai.sanitizers.AccessibilityTreeExtractor;
import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.testng.annotations.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.testng.Assert.*;

/**
 * The shared accessibility module (BrowserScripts.AX_CORE_JS) and its consumers in Tiers 1, 2 and 3: one JavaScript definition
 * reaches the harvest, the baseline capture and the Tier-3 tree; the computed role / name / states enter the cold word pool, the cold
 * candidate filters and the Tier-3 candidate lines; live states never reach a stored baseline; warm structural terms are untouched.
 * (The AccName / ARIA behaviour of the JavaScript itself is checked against a DOM by src/test/js/accname.test.cjs.)
 */
public class AccessibilityWiringTest {

    // ───────────── one definition, three consumers ─────────────

    @Test
    public void harvestAndCaptureHelpersStartWithTheSharedModule() {
        assertTrue(CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS.startsWith(BrowserScripts.AX_CORE_JS),
                "the harvest / capture helpers must embed the one accessibility module, not a copy");
        for (String fn : new String[]{"function __axRole(", "function __axName(", "function __axStates(", "function __axDisabled(", "function __axReadonly("}) {
            assertEquals(count(BrowserScripts.AX_CORE_JS, fn), 1, fn);
            assertEquals(count(CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS, fn), 1, fn + " defined twice in the harvest helpers");
        }
    }

    @Test
    public void structuralSignatureEmitsComputedRoleNameAndStatesThroughTheModule() {
        String js = CandidateAttributeBatcher.SHARED_DOM_HELPERS_JS;
        assertTrue(js.contains("var axr = __axRole(el); if (axr) o.axr = axr;"));
        assertTrue(js.contains("var axn = __axName(el, axr); if (axn) o.axn = axn;"));
        assertTrue(js.contains("var axs = __axStates(el); if (axs) o.axs = axs;"));
        assertTrue(js.contains("if (__axDisabled(el)) o.dis = 1;"), "disabled has one definition (incl. fieldset and inherited aria-disabled)");
        assertTrue(js.contains("if (__axReadonly(el)) o.ro = 1;"));
        assertFalse(js.contains("dsb"), "the former private disabled rule must be gone");
    }

    @Test
    public void tierThreeTreeUsesTheModuleAndNeverPrintsFieldValues() throws Exception {
        String tree = (String) staticField(AccessibilityTreeExtractor.class, "AX_TREE_SCRIPT");
        assertTrue(tree.startsWith(BrowserScripts.AX_CORE_JS), "the Tier-3 tree must run on the shared module");
        assertTrue(tree.contains("__axRole(node)") && tree.contains("__axName(node, role)") && tree.contains("__axStates(node)"));
        assertFalse(tree.contains("value=\""), "the tree must never print a field's value (typed text)");
        assertFalse(tree.contains("el.value"), "the tree must never read a field's value");
        assertFalse(tree.contains("function getName("), "no second name algorithm");
    }

    @Test
    public void javascriptWhitespaceClassesSurviveTheJavaTextBlocks() throws Exception {
        // a Java text block turns a bare \s into a space: the regexes must arrive in the browser as \s
        String tree = (String) staticField(AccessibilityTreeExtractor.class, "AX_TREE_SCRIPT");
        for (String js : new String[]{BrowserScripts.AX_CORE_JS, tree}) {
            assertTrue(js.contains("/\\s+/"), "\\s must reach the JavaScript");
            assertFalse(js.contains("/ +/"), "a collapsed \\s (space class) must not appear");
        }
        assertTrue(tree.contains("join('\\n')"), "the tree joins lines with a JavaScript newline escape");
    }

    // ───────────── live states never stored ─────────────

    @Test
    public void accessibilityStatesAreLiveAndNeverPersistedButRoleAndNameAre() throws Exception {
        Method sanitize = ElementFingerprint.class.getDeclaredMethod("sanitizeStruct", Object.class);
        sanitize.setAccessible(true);
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("own", "Pay");
        st.put("axr", "button");
        st.put("axn", "Pay now");
        st.put("axs", "disabled pressed");
        st.put("dis", 1L);
        st.put("ro", 1L);
        @SuppressWarnings("unchecked")
        Map<String, Object> kept = (Map<String, Object>) sanitize.invoke(null, st);
        assertEquals(kept.keySet(), java.util.Set.of("own", "axr", "axn"));
        assertEquals(kept.get("axr"), "button");
        assertEquals(kept.get("axn"), "Pay now");
    }

    @Test
    public void warmStructuralTermsIgnoreTheNewKeys() {
        Map<String, Object> plain = new HashMap<>(Map.of("tag", "button", "struct", new HashMap<>(Map.of("own", "Pay", "cc", 1L, "lbl", "Pay"))));
        Map<String, Object> withAx = new HashMap<>(Map.of("tag", "button", "struct",
                new HashMap<>(Map.of("own", "Pay", "cc", 1L, "lbl", "Pay", "axr", "button", "axn", "Pay now", "axs", "pressed"))));
        ElementFingerprint baseline = new ElementFingerprint();
        double[] a = StructuralTerms.row(baseline, plain);
        double[] b = StructuralTerms.row(baseline, withAx);
        assertEquals(b.length, a.length);
        for (int i = 0; i < a.length; i++) assertEquals(Double.doubleToLongBits(b[i]), Double.doubleToLongBits(a[i]), "term " + i);
    }

    // ───────────── Tier 2: cold candidate filters ─────────────

    @Test
    public void widgetRoleKeepsWidgetsAndDropsStructure() {
        assertEquals(ColdIntent.widgetRole(Map.of("axr", "button")), "button");
        assertEquals(ColdIntent.widgetRole(Map.of("axr", " GridCell ")), "gridcell");
        assertEquals(ColdIntent.widgetRole(Map.of("axr", "searchbox")), "searchbox");
        for (String structural : new String[]{"row", "cell", "listitem", "heading", "navigation", "img", "none", "generic"}) {
            assertNull(ColdIntent.widgetRole(Map.of("axr", structural)), structural);
        }
        assertNull(ColdIntent.widgetRole(Map.of()));
        assertNull(ColdIntent.widgetRole(null));
        assertNull(ColdIntent.widgetRole(Map.of("axr", 3)));
    }

    @Test
    public void computedButtonRoleEarnsTheWidgetPreferenceExactlyOnce() {
        ColdIntent intent = ColdIntent.of(By.id("search-button"), "clickOnElement");
        Map<String, Object> plain = candidate("input", "image", null, null);
        Map<String, Object> computed = candidate("input", "image", null, "button");
        double delta = intent.adjustment(computed) - intent.adjustment(plain);
        assertEquals(delta, ColdIntent.WIDGET_WEIGHT, 1e-12, "input[type=image] is a button (HTML-AAM) for the locator's 'button' word");
    }

    @Test
    public void explicitRoleAlwaysWinsOverTheComputedOne() {
        ColdIntent intent = ColdIntent.of(By.id("search-button"), "clickOnElement");
        Map<String, Object> explicitNone = candidate("input", "image", "presentation", "button");
        Map<String, Object> explicitNoneNoAx = candidate("input", "image", "presentation", null);
        assertEquals(intent.adjustment(explicitNone), intent.adjustment(explicitNoneNoAx), 1e-12);
    }

    @Test
    public void computedComboboxNeverMakesANativeSelectTypeable() {
        ColdIntent typing = ColdIntent.of(By.id("country"), "sendData");
        assertTrue(Double.isInfinite(typing.adjustment(candidate("select", null, null, "combobox"))),
                "editability keeps the explicit role only: a native select never takes typed text");
        assertFalse(Double.isInfinite(typing.adjustment(candidate("div", null, "combobox", null))),
                "an explicit ARIA combobox still takes text");
    }

    @Test
    public void gridCellsAreClickTargetsAndControlsButPlainCellsAreNot() {
        ColdIntent click = ColdIntent.of(By.id("total"), "clickOnElement");
        double grid = click.adjustment(candidate("td", null, null, "gridcell"));
        double cell = click.adjustment(candidate("td", null, null, "cell"));
        assertEquals(grid - cell, 0.08, 1e-12, "a grid cell is interactive; a table cell keeps the non-interactive penalty");
        ColdIntent enabled = ColdIntent.of(By.id("total"), "isElementEnabled");
        assertFalse(Double.isInfinite(enabled.adjustment(candidate("td", null, null, "gridcell"))));
        assertTrue(Double.isInfinite(enabled.adjustment(candidate("td", null, null, "cell"))));
    }

    // ───────────── Tier 1: cold word pool ─────────────

    @Test
    public void computedNameJoinsTheColdWordPool() {
        Map<String, Object> legend = pooled(0, "fieldset", Map.of("axr", "group", "axn", "Shipping address"));
        Map<String, Object> other = pooled(1, "div", Map.of());
        other.put("text", "Billing");
        HealingHints hints = new HealingHints();
        BaselineStore.evaluateHarvestedCandidates(mock(WebDriver.class), null, null, List.of(other, legend),
                By.id("shipping-address"), "getText", null, null, hints);
        assertFalse(hints.shortlist().isEmpty());
        assertEquals(hints.shortlist().get(0).poolIdx(), 0, "the legend-named fieldset matches 'shipping address' through its accessible name");
        assertTrue(hints.isFromV8Pool(), "a lexical match was found (score > 0)");
    }

    @Test
    public void structuralRolesNeverBecomeWords() {
        Map<String, Object> row = pooled(0, "tr", Map.of("axr", "row"));
        HealingHints hints = new HealingHints();
        BaselineStore.evaluateHarvestedCandidates(mock(WebDriver.class), null, null, List.of(row),
                By.id("row"), "getText", null, null, hints);
        assertFalse(hints.isFromV8Pool(), "'row' must not match through the computed structural role");
    }

    @Test
    public void widgetRoleBecomesAWord() {
        Map<String, Object> link = pooled(0, "a", Map.of("axr", "link"));
        HealingHints hints = new HealingHints();
        BaselineStore.evaluateHarvestedCandidates(mock(WebDriver.class), null, null, List.of(link),
                By.id("link"), "clickOnElement", null, null, hints);
        assertTrue(hints.isFromV8Pool(), "a[href] is a link: the locator's 'link' word matches");
    }

    // ───────────── Tier 3: candidate lines ─────────────

    @Test
    public void promptLineCarriesComputedRoleNameAndStates() {
        Map<String, Object> attrs = new HashMap<>(Map.of("tag", "input", "type", "text",
                "struct", Map.of("axr", "searchbox", "axn", "Search products", "axs", "required")));
        String line = tier2(attrs, "input", "", "").toPromptLine();
        assertTrue(line.contains("role=\"searchbox\""), line);
        assertTrue(line.contains("accname=\"Search products\""), line);
        assertTrue(line.contains("state=\"required\""), line);
    }

    @Test
    public void promptLineOmitsANameThatRepeatsTextOrAriaAndFallsBackForNone() {
        Map<String, Object> attrs = new HashMap<>(Map.of("tag", "button", "struct", Map.of("axr", "button", "axn", "Save")));
        String line = tier2(attrs, "button", "Save", "").toPromptLine();
        assertFalse(line.contains("accname="), line);
        Map<String, Object> none = new HashMap<>(Map.of("tag", "img", "struct", Map.of("axr", "none")));
        assertTrue(tier2(none, "img", "", "").toPromptLine().contains("role=\"img\""), "axr 'none' falls back to the tag table");
        Map<String, Object> explicit = new HashMap<>(Map.of("tag", "div", "role", "tab", "struct", Map.of("axr", "button")));
        assertTrue(tier2(explicit, "div", "", "").toPromptLine().contains("role=\"tab\""), "explicit role wins");
    }

    // ───────────── helpers ─────────────

    private static Map<String, Object> candidate(String tag, String type, String role, String axr) {
        Map<String, Object> a = new HashMap<>();
        a.put("tag", tag);
        if (type != null) a.put("type", type);
        if (role != null) a.put("role", role);
        Map<String, Object> st = new HashMap<>();
        if (axr != null) st.put("axr", axr);
        a.put("struct", st);
        return a;
    }

    private static Map<String, Object> pooled(int idx, String tag, Map<String, Object> struct) {
        Map<String, Object> a = new HashMap<>();
        a.put("_poolIdx", (long) idx);
        a.put("tag", tag);
        a.put("visible", Boolean.TRUE);
        a.put("struct", new HashMap<>(struct));
        return a;
    }

    private static HealingHints.Tier2Candidate tier2(Map<String, Object> attrs, String tag, String text, String aria) {
        return new HealingHints.Tier2Candidate(1, 0, tag, "", text, "", "", "", aria, "", "", 0.5, 0.5, 0.5, attrs);
    }

    private static int count(String s, String sub) {
        int n = 0;
        for (int i = s.indexOf(sub); i >= 0; i = s.indexOf(sub, i + 1)) n++;
        return n;
    }

    private static Object staticField(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }
}

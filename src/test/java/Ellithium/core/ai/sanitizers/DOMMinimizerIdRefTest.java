package Ellithium.core.ai.sanitizers;

import org.testng.Assert;
import org.testng.annotations.Test;

/** Machine-generated ARIA id references never reach the minimized DOM, so two loads of the same page minimize identically. */
public class DOMMinimizerIdRefTest {

    private static String page(String generatedId) {
        return "<html><body><nav id=\"main-nav\">"
                + "<input type=\"text\" aria-label=\"City Filter\" role=\"combobox\" aria-controls=\"autocomplete-" + generatedId
                + "\" aria-owns=\"autocomplete-" + generatedId + "\" aria-haspopup=\"listbox\">"
                + "<button type=\"button\" aria-controls=\"navbarContent\" aria-expanded=\"false\">Menu</button>"
                + "</nav></body></html>";
    }

    @Test
    public void twoLoadsWithDifferentGeneratedIdsMinimizeIdentically() {
        String first = DOMMinimizer.minimize(page("mx7fu3cbvhdow6f3k1e"));
        String second = DOMMinimizer.minimize(page("mx7furg3i4ah7egghh8"));
        Assert.assertEquals(first, second);
        Assert.assertFalse(first.contains("autocomplete-"), first);
        Assert.assertTrue(first.contains("aria-controls=\"navbarContent\""), "a stable reference is kept: " + first);
        Assert.assertTrue(first.contains("aria-label=\"City Filter\""), first);
    }

    @Test
    public void onlyGeneratedTokensAreRemovedFromAReferenceList() {
        String html = "<div aria-describedby=\"help-text 3f2b9c1e-8a7d-4c2b-9e1f-0a1b2c3d4e5f mui-1234\" aria-owns=\"menu-panel\"></div>";
        Assert.assertEquals(DOMMinimizer.stripVolatileIdRefs(html),
                "<div aria-describedby=\"help-text\" aria-owns=\"menu-panel\"></div>");
    }

    @Test
    public void generatedVersusStableTokens() {
        for (String generated : new String[]{"autocomplete-mx7fu3cbvhdow6f3k1e", "radix-v1a9k3x7q2", "mui-1234", "listbox-123456",
                "3f2b9c1e-8a7d-4c2b-9e1f-0a1b2c3d4e5f"}) {
            Assert.assertTrue(DOMMinimizer.isVolatileIdToken(generated), generated);
        }
        for (String stable : new String[]{"navbarContent", "main-menu", "tab3panel", "h1-title", "step-2-details", "item12abc"}) {
            Assert.assertFalse(DOMMinimizer.isVolatileIdToken(stable), stable);
        }
    }
}

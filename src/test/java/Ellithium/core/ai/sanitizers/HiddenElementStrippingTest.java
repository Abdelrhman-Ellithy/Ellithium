package Ellithium.core.ai.sanitizers;

import org.testng.annotations.Test;

import static org.testng.Assert.*;

/**
 * Depth-balanced removal of hidden elements (DOMMinimizer.removeHiddenElements): the former regexes ended a hidden element at the FIRST
 * closing tag of any element, cutting nested hidden containers short and eating live siblings after a hidden void element.
 */
public class HiddenElementStrippingTest {

    @Test
    public void nestedSameNameHiddenContainerIsRemovedWhole() {
        String html = "<div hidden><div>secret <div>deeper</div> tail</div>after-inner</div><button>Pay</button>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), "<button>Pay</button>");
    }

    @Test
    public void liveSiblingAfterAHiddenVoidElementSurvives() {
        String html = "<input type=\"hidden\" hidden value=\"x\"><span>Total</span><img hidden src=\"a.png\"/><a href=\"/next\">Next</a>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), "<span>Total</span><a href=\"/next\">Next</a>");
    }

    @Test
    public void inlineHidingStylesAreRecognised() {
        String html = "<section style=\"color:red; display : none\"><p>gone</p></section><p style='visibility:hidden'>x</p><p>kept</p>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), "<p>kept</p>");
    }

    @Test
    public void ariaHiddenAndDataHiddenAreNotTheHiddenAttribute() {
        String html = "<button aria-hidden=\"true\">A</button><div data-hidden=\"1\">B</div><div class=\"hidden-sm\">C</div>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), html);
    }

    @Test
    public void quotedGreaterThanInsideAnAttributeDoesNotEndTheTag() {
        String html = "<div hidden data-x=\"a > b\"><span>x</span></div><b title='1 > 0'>kept</b>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), "<b title='1 > 0'>kept</b>");
    }

    @Test
    public void unbalancedHiddenTagDropsOnlyItself() {
        String html = "<div hidden><p>a</p><button>Live</button>";
        assertEquals(DOMMinimizer.removeHiddenElements(html), "<p>a</p><button>Live</button>");
    }

    @Test
    public void adversarialInputStaysLinear() {
        String html = "<div hidden>".repeat(20_000) + "<button>Live</button>";
        long t0 = System.nanoTime();
        String out = DOMMinimizer.removeHiddenElements(html);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "200 KB of unbalanced hidden tags must not go quadratic");
        assertTrue(out.endsWith("<button>Live</button>"));
    }

    @Test
    public void scriptsAreStrippedBeforeHiddenMatchingInTheFullMinimizer() {
        String html = "<main><div hidden><script>var s='</div>';</script><p>secret</p></div><button id=\"go\">Go</button></main>";
        String out = DOMMinimizer.cleanFragment(html);
        assertFalse(out.contains("secret"), out);
        assertTrue(out.contains("<button id=\"go\">Go</button>"), out);
    }

    @Test
    public void nullAndPlainTextPassThrough() {
        assertNull(DOMMinimizer.removeHiddenElements(null));
        assertEquals(DOMMinimizer.removeHiddenElements("no tags here"), "no tags here");
    }
}

package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class BaselineStabilityTest {

    private static final Gson GSON = new Gson();

    private static ElementFingerprint fp(String json) {
        return GSON.fromJson(json, ElementFingerprint.class);
    }

    private static Map<String, Object> cand(String tag, String id, String text, String cls) {
        Map<String, Object> m = new HashMap<>();
        m.put("tag", tag);
        if (id != null) m.put("id", id);
        if (text != null) m.put("text", text);
        if (cls != null) m.put("class", cls);
        return m;
    }

    @Test
    public void nullAndEmptyHistory_noLatest() {
        Assert.assertNull(BaselineStability.of(null).latest());
        Assert.assertNull(BaselineStability.of(List.of()).latest());
    }

    @Test
    public void singleEntry_returnsSameObjects() {
        ElementFingerprint a = fp("{tagName:'a',text:'Summer sale',id:'promo',className:'card active'}");
        List<ElementFingerprint> h = List.of(a);
        BaselineStability.View v = BaselineStability.of(h);
        Assert.assertSame(v.latest(), a);
        Assert.assertSame(v.history(), h);
        Assert.assertFalse(v.rotating());
    }

    @Test
    public void agreeingHistory_returnsSameObjects_evenWithCaseAndWhitespaceNoise() {
        ElementFingerprint a = fp("{tagName:'a',text:'Summer  Sale ',id:'promo',className:'card hero'}");
        ElementFingerprint b = fp("{tagName:'a',text:'summer sale',id:'promo',className:'hero card'}");
        ElementFingerprint c = fp("{tagName:'a',text:'Summer Sale',id:'PROMO',className:'card hero'}");
        List<ElementFingerprint> h = List.of(a, b, c);
        BaselineStability.View v = BaselineStability.of(h);
        Assert.assertSame(v.latest(), c);
        Assert.assertSame(v.history(), h);
        Assert.assertFalse(v.rotating());
        Map<String, Object> cd = cand("a", "promo", "Summer Sale", "card hero");
        Assert.assertEquals(v.latest().scoreSimilarity(cd), c.scoreSimilarity(cd), 0.0);
    }

    @Test
    public void emptyVersusValue_isNotVolatile() {
        ElementFingerprint a = fp("{tagName:'button',id:'go'}");
        ElementFingerprint b = fp("{tagName:'button',id:'go',text:'Go'}");
        BaselineStability.View v = BaselineStability.of(List.of(a, b));
        Assert.assertSame(v.latest(), b);
        Assert.assertFalse(v.rotating());
    }

    @Test
    public void rotatingText_dropsTextKeepsIdentityAndStructure() {
        ElementFingerprint a = fp("{tagName:'a',text:'Summer sale',ariaLabel:'Summer sale',id:'promo-card',"
                + "className:'card slide-active',landmark:'main',idXPath:'//main/div[2]/a',childIndex:2,parentTag:'div',"
                + "dupCount:1,dupOrdinal:0,role:'link'}");
        ElementFingerprint b = fp("{tagName:'a',text:'Winter deals',ariaLabel:'Winter deals',id:'promo-card',"
                + "className:'card',landmark:'main',idXPath:'//main/div[2]/a',childIndex:2,parentTag:'div',"
                + "dupCount:1,dupOrdinal:0,role:'link'}");
        ElementFingerprint c = fp("{tagName:'a',text:'Spring offers',ariaLabel:'Spring offers',id:'promo-card',"
                + "className:'card slide-active',landmark:'main',idXPath:'//main/div[2]/a',childIndex:2,parentTag:'div',"
                + "dupCount:1,dupOrdinal:0,role:'link'}");
        List<ElementFingerprint> h = List.of(a, b, c);
        BaselineStability.View v = BaselineStability.of(h);
        Assert.assertTrue(v.rotating());
        Assert.assertTrue(v.volatileFields().containsAll(List.of("text", "ariaLabel", "className")));
        ElementFingerprint s = v.latest();
        Assert.assertNotSame(s, c);
        Assert.assertNull(s.getText());
        Assert.assertNull(s.getAriaLabel());
        Assert.assertEquals(s.getId(), "promo-card");
        Assert.assertEquals(s.getClassName(), "card");
        Assert.assertEquals(s.getTagName(), "a");
        Assert.assertEquals(s.getLandmark(), "main");
        Assert.assertEquals(s.getIdXPath(), "//main/div[2]/a");
        Assert.assertEquals(s.getChildIndex(), 2);
        Assert.assertEquals(s.getParentTag(), "div");
        Assert.assertEquals(s.getDupCount(), 1);
        Assert.assertEquals(s.getDupOrdinal(), 0);
        Assert.assertEquals(s.getRole(), "link");
        // older entries untouched, latest replaced: multi-fingerprint max scoring still sees them
        Assert.assertEquals(v.history().size(), 3);
        Assert.assertSame(v.history().get(0), a);
        Assert.assertSame(v.history().get(1), b);
        Assert.assertSame(v.history().get(2), s);
        // stored originals are not mutated
        Assert.assertEquals(c.getText(), "Spring offers");
        // the same slot now shows rotated text: the stabilized baseline no longer penalises it
        Map<String, Object> rotated = cand("a", "promo-card", "Autumn picks", "card");
        Assert.assertTrue(s.scoreSimilarity(rotated) > c.scoreSimilarity(rotated),
                "stabilized " + s.scoreSimilarity(rotated) + " vs raw " + c.scoreSimilarity(rotated));
    }

    @Test
    public void rotatingId_dropsIdFromFieldAndAttrBag_keepsName() {
        ElementFingerprint a = fp("{tagName:'button',id:'item-123',name:'add-to-cart',text:'Add',attrBag:{id:'item-123',name:'add-to-cart'}}");
        ElementFingerprint b = fp("{tagName:'button',id:'item-456',name:'add-to-cart',text:'Add',attrBag:{id:'item-456',name:'add-to-cart'}}");
        BaselineStability.View v = BaselineStability.of(List.of(a, b));
        Assert.assertTrue(v.rotating());
        Assert.assertEquals(v.volatileFields(), List.of("id"));
        ElementFingerprint s = v.latest();
        Assert.assertNull(s.getId());
        Assert.assertNull(s.bag().get("id"));
        Assert.assertEquals(s.bag().get("name"), "add-to-cart");
        Assert.assertEquals(s.getName(), "add-to-cart");
        Assert.assertEquals(s.getText(), "Add");
    }

    @Test
    public void hrefDifferingOnlyInOpaqueQueryKeys_isNotVolatile() {
        ElementFingerprint a = fp("{tagName:'a',text:'Docs',href:'/docs?token=abc'}");
        ElementFingerprint b = fp("{tagName:'a',text:'Docs',href:'/docs?token=xyz'}");
        BaselineStability.View v = BaselineStability.of(List.of(a, b));
        Assert.assertSame(v.latest(), b);
        Assert.assertFalse(v.rotating());
    }

    @Test
    public void safetyFallback_keepsOriginalWhenNothingDiscriminatingWouldRemain() {
        ElementFingerprint a = fp("{tagName:'a',text:'Story one',href:'/news/1',className:'teaser'}");
        ElementFingerprint b = fp("{tagName:'a',text:'Story two',href:'/news/2',className:'teaser'}");
        List<ElementFingerprint> h = List.of(a, b);
        BaselineStability.View v = BaselineStability.of(h);
        Assert.assertTrue(v.rotating());
        Assert.assertSame(v.latest(), b);
        Assert.assertSame(v.history(), h);
    }

    @Test
    public void hasDiscriminatingContent_classOnlyIsNotEnough() {
        Assert.assertFalse(BaselineStability.hasDiscriminatingContent(fp("{tagName:'a',className:'teaser'}")));
        Assert.assertTrue(BaselineStability.hasDiscriminatingContent(fp("{tagName:'a',className:'teaser',name:'x'}")));
    }
    @Test
    public void store_getBaseline_learnsRotationFromPassingCaptures() {
        org.openqa.selenium.WebDriver driver = org.mockito.Mockito.mock(org.openqa.selenium.WebDriver.class);
        org.mockito.Mockito.when(driver.getCurrentUrl()).thenReturn("https://example.com/home");
        org.mockito.Mockito.when(driver.getTitle()).thenReturn("Home");
        String name = "featured-" + System.nanoTime();
        org.openqa.selenium.By locator = org.openqa.selenium.By.name(name);
        String key = BaselineStore.pageKey(driver, locator.toString());
        try {
            for (String text : new String[]{"First story", "First story"}) {
                org.openqa.selenium.WebElement el = org.mockito.Mockito.mock(org.openqa.selenium.WebElement.class);
                org.mockito.Mockito.when(el.getTagName()).thenReturn("a");
                org.mockito.Mockito.when(el.getAttribute("name")).thenReturn(name);
                org.mockito.Mockito.when(el.getText()).thenReturn(text);
                BaselineStore.capture(driver, locator, el);
            }
            List<ElementFingerprint> raw = BaselineStore.getAllBaselines(key);
            Assert.assertEquals(raw.size(), 1, "an unchanged element refreshes its snapshot instead of appending a duplicate");
            Assert.assertSame(BaselineStore.getBaseline(key), raw.getLast(), "agreeing history: same object");

            org.openqa.selenium.WebElement rotated = org.mockito.Mockito.mock(org.openqa.selenium.WebElement.class);
            org.mockito.Mockito.when(rotated.getTagName()).thenReturn("a");
            org.mockito.Mockito.when(rotated.getAttribute("name")).thenReturn(name);
            org.mockito.Mockito.when(rotated.getText()).thenReturn("Second story");
            BaselineStore.capture(driver, locator, rotated);

            raw = BaselineStore.getAllBaselines(key);
            Assert.assertEquals(raw.size(), 2, "a changed element appends a new distinct snapshot");
            Assert.assertEquals(raw.getLast().getText(), "Second story", "the store keeps the raw capture");
            ElementFingerprint healView = BaselineStore.getBaseline(key);
            Assert.assertNull(healView.getText(), "rotating text is not trusted for healing");
            Assert.assertEquals(healView.getName(), name);
        } finally {
            BaselineStore.removeKey(key);
        }
    }
}

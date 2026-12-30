package Ellithium.core.ai.scoring;

import Ellithium.core.ai.models.HealingHints;
import org.openqa.selenium.By;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cold start (no baseline to cross-validate against): a unique mutation hit is taken only through a mutation that keeps the whole old
 * value, and for an interactive action only when the element is displayed; every other hit is handed to Tier 2 as a hint.
 */
public class ColdStartMutationGateTest {

    @BeforeMethod
    public void reset() {
        LocatorMutationEngine.resetCache();
    }

    /** A driver on which exactly the mutations accepted by {@code hits} find {@code el}; everything else finds nothing. */
    private static WebDriver driverFinding(WebElement el, Predicate<String> hits) {
        WebDriver driver = mock(WebDriver.class);
        when(driver.findElement(any(By.class))).thenThrow(new NoSuchElementException("no such element"));
        lenient().when(driver.findElements(any(By.class))).thenAnswer(inv -> {
            By by = inv.getArgument(0);
            return by != null && hits.test(by.toString()) ? List.of(el) : Collections.emptyList();
        });
        return driver;
    }

    @Test
    public void lossyClassFragmentHitBecomesAHintInsteadOfAColdStartHeal() {
        WebElement fragmentHit = mock(WebElement.class);
        // By.className("login-btn") -> only the substring fallback [class*='login-btn'] finds an element
        WebDriver driver = driverFinding(fragmentHit, s -> s.contains("*="));
        HealingHints hints = new HealingHints();
        LocatorMutationEngine.MutationHit hit = LocatorMutationEngine.findMutationHit(By.className("login-btn"), driver, null, hints, false);
        Assert.assertNull(hit, "a fragment of the old value is not taken without a baseline");
        Assert.assertEquals(hints.size(), 1);
        Assert.assertTrue(hints.shortlist().get(0).evidence().contains("lossy"), hints.shortlist().get(0).evidence());
    }

    @Test
    public void hiddenUniqueHitIsNotTakenForAnInteractiveAction() {
        WebElement hidden = mock(WebElement.class);
        when(hidden.isDisplayed()).thenReturn(false);
        // By.id("submit_btn") -> the spelling variant By.id("submit-btn") finds a hidden element
        WebDriver driver = driverFinding(hidden, s -> s.equals("By.id: submit-btn"));
        HealingHints hints = new HealingHints();
        Assert.assertNull(LocatorMutationEngine.findMutationHit(By.id("submit_btn"), driver, null, hints, true),
                "a click / type on a hidden element is not a cold-start heal");
        Assert.assertTrue(hints.shortlist().get(0).evidence().contains("not displayed"));

        // the same hidden hit is fine for a presence lookup (findWebElement / waits): unchanged behaviour
        LocatorMutationEngine.resetCache();
        LocatorMutationEngine.MutationHit presence = LocatorMutationEngine.findMutationHit(By.id("submit_btn"), driver, null, new HealingHints(), false);
        Assert.assertNotNull(presence);
        Assert.assertSame(presence.element(), hidden);
        Assert.assertEquals(presence.score(), LocatorMutationEngine.COLD_START_MUTATION_SCORE);
    }

    @Test
    public void wholeValueRespellingOfADisplayedElementIsStillTaken() {
        WebElement shown = mock(WebElement.class);
        when(shown.isDisplayed()).thenReturn(true);
        WebDriver driver = driverFinding(shown, s -> s.equals("By.id: submit-btn"));
        HealingHints hints = new HealingHints();
        LocatorMutationEngine.MutationHit hit = LocatorMutationEngine.findMutationHit(By.id("submit_btn"), driver, null, hints, true);
        Assert.assertNotNull(hit, "a new spelling of the whole old value on a displayed element heals as before");
        Assert.assertSame(hit.element(), shown);
        Assert.assertTrue(hints.isEmpty());
        Assert.assertSame(LocatorMutationEngine.tryMutations(By.id("submit_btn"), driver, null, new HealingHints()), shown,
                "tryMutations returns the same element as before");
    }
    @Test
    public void dropTokenVariantIsNoLongerAColdStartHeal() {
        WebElement btn = mock(WebElement.class);
        when(btn.isDisplayed()).thenReturn(true);
        // By.id("loginBtn") -> only the token-dropping variant By.id("btn") finds an element: evidence for Tier 2, never a 0.92 heal
        WebDriver driver = driverFinding(btn, s -> s.equals("By.id: btn"));
        HealingHints hints = new HealingHints();
        Assert.assertNull(LocatorMutationEngine.findMutationHit(By.id("loginBtn"), driver, null, hints, true),
                "a variant that dropped tokens is not the same identity");
        Assert.assertEquals(hints.size(), 1);
        Assert.assertTrue(hints.shortlist().get(0).evidence().contains("partial"), hints.shortlist().get(0).evidence());
    }

    @Test
    public void wholeValueIncludesAttributeSwapsAndReformattedLiterals() {
        By old = By.id("loginBtn");
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(old, By.id("login-btn")));
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(old, By.name("login_btn")));
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(old, By.cssSelector("[data-testid='login-btn']")));
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(old, By.xpath("//*[@aria-label='Login Btn']")));
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(old, By.id("btn")), "dropped first token");
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(old, By.id("login")), "dropped last token");
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(old, By.id("btn-login")), "reordered tokens");
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(By.id("submitLoginForm"), By.cssSelector("#login-form")), "dropped token");
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(By.cssSelector(".save-button"), By.cssSelector(".saveButton")));
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(By.id("user-name"), By.id("username")), "joined words: a new spelling");
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(By.id("signin"), By.id("sign-in")), "split words: a new spelling");
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(By.id("loginBtn"), By.id("btnlogin")), "reordered, then joined: not the same");
    }

    @Test
    public void tokenAgreementIsAHintNotAHeal() {
        WebElement agreed = mock(WebElement.class);
        when(agreed.isDisplayed()).thenReturn(true);
        // every contains-fallback of a multi-token id finds the same element: votes agree, but substring votes are evidence only
        WebDriver driver = driverFinding(agreed, s -> s.contains("*="));
        HealingHints hints = new HealingHints();
        LocatorMutationEngine.MutationHit hit = LocatorMutationEngine.findMutationHit(By.id("userEmailField"), driver, null, hints, true);
        Assert.assertNull(hit, "token agreement no longer commits at Tier 1");
        Assert.assertFalse(hints.isEmpty(), "the agreed element still reaches Tier 2 as a candidate");
        Assert.assertSame(hints.shortlist().get(0).element(), agreed);
    }
    @Test
    public void cssModuleHashRotationIsAColdStartRespelling() {
        By old = By.cssSelector(".Header_nav__x8k2m > button:nth-child(2)");
        By rotated = By.cssSelector("[class*='Header_nav__'] > button:nth-child(2)");
        Assert.assertTrue(LocatorMutationEngine.generateMutations(old).contains(rotated), LocatorMutationEngine.generateMutations(old).toString());
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(old, rotated), "only the build hash changed");
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(old, By.cssSelector("[class*='Header__'] > button:nth-child(2)")));

        WebElement btn = mock(WebElement.class);
        when(btn.isDisplayed()).thenReturn(true);
        WebDriver driver = driverFinding(btn, s -> s.equals("By.cssSelector: [class*='Header_nav__'] > button:nth-child(2)"));
        LocatorMutationEngine.MutationHit hit = LocatorMutationEngine.findMutationHit(old, driver, null, new HealingHints(), true);
        Assert.assertNotNull(hit, "the same selector with the module class matched by its stable prefix heals at cold start");
        Assert.assertSame(hit.element(), btn);

        // with a baseline the warm mutation pass keeps its previous mutation list: the rotation is never tried there
        LocatorMutationEngine.resetCache();
        Ellithium.core.ai.models.ElementFingerprint baseline = mock(Ellithium.core.ai.models.ElementFingerprint.class);
        Assert.assertNull(LocatorMutationEngine.findMutationHit(old, driver, baseline, new HealingHints(), true));
    }

    @Test
    public void hiddenFileInputIsStillAValidColdStartHit() {
        WebElement upload = mock(WebElement.class);
        when(upload.isDisplayed()).thenReturn(false);
        when(upload.getTagName()).thenReturn("input");
        when(upload.getAttribute("type")).thenReturn("file");
        WebDriver driver = driverFinding(upload, s -> s.equals("By.id: upload-file"));
        LocatorMutationEngine.MutationHit hit = LocatorMutationEngine.findMutationHit(By.id("upload_file"), driver, null, new HealingHints(), true);
        Assert.assertNotNull(hit, "file inputs are hidden behind styled buttons and still take sendKeys(path)");
    }

    @Test
    public void nonLatinValuesKeepTheirTokens() {
        Assert.assertEquals(LocatorMutationEngine.valueTokens(By.linkText("تسجيل الدخول")), List.of("تسجيل", "الدخول"));
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(By.linkText("تسجيل الدخول"), By.xpath("//a[normalize-space()='تسجيل  الدخول']")));
    }
    @Test
    public void warmPassNeverProbesTheColdOnlyRotation() {
        By old = By.cssSelector(".Header_nav__x8k2m > button:nth-child(2)");
        By rotated = By.cssSelector("[class*='Header_nav__'] > button:nth-child(2)");
        WebElement btn = mock(WebElement.class);
        WebDriver driver = driverFinding(btn, s -> s.equals(rotated.toString()));
        Ellithium.core.ai.models.ElementFingerprint baseline = mock(Ellithium.core.ai.models.ElementFingerprint.class);
        Assert.assertNull(LocatorMutationEngine.findMutationHit(old, driver, baseline, new HealingHints(), true));
        org.mockito.Mockito.verify(driver, org.mockito.Mockito.never()).findElements(rotated);
        org.mockito.ArgumentCaptor<By> probed = org.mockito.ArgumentCaptor.forClass(By.class);
        org.mockito.Mockito.verify(driver, org.mockito.Mockito.atLeastOnce()).findElements(probed.capture());
        java.util.List<By> expected = new java.util.ArrayList<>(LocatorMutationEngine.generateMutations(old));
        expected.remove(rotated);
        java.util.List<By> seen = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(probed.getAllValues()));
        Assert.assertEquals(seen, expected.subList(0, seen.size()), "the warm pass probes the base mutation list, in base order");
        org.mockito.Mockito.verifyNoInteractions(baseline);
    }

    @Test
    public void wholeValueComparisonIgnoresOnlyBuildHashes() {
        Assert.assertEquals(LocatorMutationEngine.valueTokens(By.cssSelector(".Card_title__3kPq9 [data-qa='save']")), List.of("save", "card", "title"), "literals first, then identifiers; the build hash 3kPq9 is dropped");
        Assert.assertTrue(LocatorMutationEngine.keepsWholeValue(By.cssSelector(".Card_title__3kPq9"), By.cssSelector(".Card_title__9zZx1")));
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(By.cssSelector(".Card_title__3kPq9"), By.cssSelector(".Card_body__3kPq9")));
        Assert.assertFalse(LocatorMutationEngine.keepsWholeValue(By.id("x8k2m"), By.id("y7j1n")), "an all-hash value has no identity to keep");
        Assert.assertNull(LocatorMutationEngine.withModuleClassPrefixes(".plain-class > a"), "no module class, no rotation");
        Assert.assertEquals(LocatorMutationEngine.withModuleClassPrefixes(".A__x8k2m .B_c__1a2b3"), "[class*='A__'] [class*='B_c__']");
    }
}

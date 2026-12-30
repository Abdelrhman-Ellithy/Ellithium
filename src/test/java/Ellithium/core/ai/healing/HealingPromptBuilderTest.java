package Ellithium.core.ai.healing;

import Ellithium.core.ai.config.AIConfigLoader;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

public class HealingPromptBuilderTest {

    @BeforeClass
    public void init() {
        AIConfigLoader.initialize();
    }

    // ── buildSystemPrompt (web) ───────────────────────────────────────────────

    @Test
    public void buildSystemPrompt_web_containsRoleIntroduction() {
        String prompt = HealingPromptBuilder.buildSystemPrompt(false);
        Assert.assertTrue(prompt.contains("expert Selenium"),
                "System prompt must establish role: " + prompt.substring(0, 100));
    }



    @Test
    public void buildSystemPrompt_web_doesNotMentionAppiumBy() {
        String prompt = HealingPromptBuilder.buildSystemPrompt(false);
        Assert.assertFalse(prompt.contains("AppiumBy"),
                "Web prompt must not mention AppiumBy");
    }

    @Test
    public void buildSystemPrompt_web_containsJsonResponseFormat() {
        String prompt = HealingPromptBuilder.buildSystemPrompt(false);
        Assert.assertTrue(prompt.contains("candidates"),
                "System prompt must specify JSON candidates format");
        Assert.assertTrue(prompt.contains("confidence"),
                "System prompt must include confidence field");
    }

    @Test
    public void buildSystemPrompt_web_referencesMaxCandidates() {
        String prompt = HealingPromptBuilder.buildSystemPrompt(false);
        int maxCandidates = AIConfigLoader.getMaxCandidates();
        Assert.assertTrue(prompt.contains(String.valueOf(maxCandidates)),
                "Prompt must embed maxCandidates=" + maxCandidates + " in response instructions");
    }





    // ── buildSystemPrompt (mobile) ────────────────────────────────────────────









    @Test
    public void buildSystemPrompt_returnsNonBlankString() {
        Assert.assertFalse(HealingPromptBuilder.buildSystemPrompt(false).isBlank());
        Assert.assertFalse(HealingPromptBuilder.buildSystemPrompt(true).isBlank());
    }

    // ── buildUserPrompt ───────────────────────────────────────────────────────

    @Test
    public void buildUserPrompt_includesBrokenLocator() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"old-login-btn\")";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("By.id(\"old-login-btn\")"),
                "User prompt must embed the broken locator");
    }

    @Test
    public void buildUserPrompt_includesMethodName_whenPresent() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.methodName = "clickLoginButton";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("clickLoginButton"),
                "User prompt must embed the method name");
    }

    @Test
    public void buildUserPrompt_includesPageClass_whenPresent() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.pageClassName = "LoginPage";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("LoginPage"),
                "User prompt must embed the page class name");
    }

    @Test
    public void buildUserPrompt_includesActionType_whenKnown() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.actionType = "clickOnElement";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("clickOnElement"),
                "User prompt must embed the action type");
    }

    @Test
    public void buildUserPrompt_excludesUnknownActionType() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.actionType = "unknown";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertFalse(prompt.contains("Action: unknown"),
                "User prompt must skip 'unknown' action type");
    }

    @Test
    public void buildUserPrompt_includesSemanticQuery_whenPresent() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.semanticQuery = "login button submit";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("login button submit"),
                "User prompt must embed the semantic intent");
    }

    @Test
    public void buildUserPrompt_wrapsLongDomWithUntrustedTags() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.minimizedDom = "<html><body><button id=\"login\">Login</button></body></html>";
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("[BEGIN UNTRUSTED DOM"),
                "DOM section must be wrapped with prompt-injection guard");
        Assert.assertTrue(prompt.contains("[END UNTRUSTED DOM]"),
                "DOM section must be closed with end tag");
    }

    @Test
    public void buildUserPrompt_truncatesDomAtMaxChars() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.minimizedDom = "X".repeat(HealingPromptBuilder.MAX_DOM_CHARS + 5000);
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("truncated"),
                "Prompt must indicate DOM was truncated when over max chars");
    }

    @Test
    public void buildUserPrompt_omitsDom_whenNull() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"x\")";
        ctx.minimizedDom = null;
        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertFalse(prompt.contains("UNTRUSTED DOM"),
                "Prompt must not add DOM section when DOM is null");
    }

    @Test
    public void buildUserPrompt_minimalContext_returnsNonBlank() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.id(\"any\")";
        Assert.assertFalse(HealingPromptBuilder.buildUserPrompt(ctx).isBlank());
    }

    @Test
    public void buildUserPrompt_includesRichStructuralBaselineFields() {
        HealingContextBuilder.HealingContext ctx = new HealingContextBuilder.HealingContext();
        ctx.brokenLocatorStr = "By.xpath(\"//nav/ol/li[2]/a\")";
        ctx.baseline = new com.google.gson.Gson().fromJson(
                "{\"tagName\":\"a\",\"landmark\":\"navigation\",\"formId\":\"nav-search\","
                + "\"href\":\"https://shop.example.com/shipping/track\",\"alt\":\"Track Package\","
                + "\"neighborText\":\"Help | Quick Tools\",\"idXPath\":\"//*[@id='top-nav']/li[2]/a\"}",
                Ellithium.core.ai.models.ElementFingerprint.class);

        String prompt = HealingPromptBuilder.buildUserPrompt(ctx);
        Assert.assertTrue(prompt.contains("- landmark: navigation"), "Prompt must expose baseline landmark: " + prompt);
        Assert.assertTrue(prompt.contains("- form-id: nav-search"), "Prompt must expose baseline form-id: " + prompt);
        Assert.assertTrue(prompt.contains("- href: https://shop.example.com/shipping/track"), "Prompt must expose baseline href: " + prompt);
        Assert.assertTrue(prompt.contains("- alt: Track Package"), "Prompt must expose baseline alt: " + prompt);
        Assert.assertTrue(prompt.contains("- neighbor-text: Help | Quick Tools"), "Prompt must expose baseline neighbor-text: " + prompt);
        Assert.assertTrue(prompt.contains("- idxpath: //*[@id='top-nav']/li[2]/a"), "Prompt must expose baseline idxpath: " + prompt);
    }
}

package Ellithium.core.ai.healing;

import Ellithium.Utilities.ai.GeminiProvider;
import Ellithium.core.ai.models.HealingHints;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;

/** Tier-3 contract: strict SELECT / ABSTAIN parsing, the gemini-3.8-flash request body, and the shortlist-only prompt. Zero network. */
public class Tier3ContractTest {

    @AfterMethod
    public void restore() {
        System.clearProperty("ai.tier3.shortlistOnly");
    }

    // ---------------- strict decision parsing ----------------
    @Test
    public void selectWithAnInRangeIndexIsAccepted() {
        var o = HealingResponseParser.parseTier3Outcome("{\"decision\":\"SELECT\",\"candidateIndex\":3,\"confidence\":0.72,\"reason\":\"same login button\"}", 15, true);
        Assert.assertTrue(o.validStructure());
        Assert.assertFalse(o.explicitAbstention());
        Assert.assertEquals(o.candidates().size(), 1);
        Assert.assertEquals(o.candidates().get(0).getCandidateIndex(), 3);
        Assert.assertEquals(o.candidates().get(0).getNewLocatorExpression(), "", "a SELECT never carries a free-form locator");
        Assert.assertEquals(o.candidates().get(0).getConfidence(), 0.72, 0.0, "the model's own confidence, not a constant");
        Assert.assertEquals(o.confidence(), 0.72, 0.0);
    }

    @Test
    public void selectConfidenceDecidesAgainstTheConfiguredFloor() {
        for (String c : List.of("0.35", "0.79", "0.80", "0.95", "1.0")) {
            var r = HealingResponseParser.parseTier3Outcome("{\"decision\":\"SELECT\",\"candidateIndex\":2,\"confidence\":" + c + "}", 15, true).candidates().get(0);
            double v = Double.parseDouble(c);
            Assert.assertEquals(r.getConfidence(), v, 0.0, c);
            Assert.assertEquals(r.isConfidentEnough(0.80), v >= 0.80, "shipped floor, confidence " + c);
            Assert.assertTrue(r.isConfidentEnough(0.35), "sensitivity floor, confidence " + c);
        }
    }

    @Test
    public void selectWithoutAUsableConfidenceNeverReachesAFloor() {
        for (String tail : List.of("", ",\"confidence\":null", ",\"confidence\":\"high\"", ",\"confidence\":1.7", ",\"confidence\":-0.2")) {
            var o = HealingResponseParser.parseTier3Outcome("{\"decision\":\"SELECT\",\"candidateIndex\":2" + tail + "}", 15, true);
            Assert.assertEquals(o.candidates().size(), 1, tail);
            Assert.assertEquals(o.candidates().get(0).getConfidence(), 0.0, 0.0, tail);
            Assert.assertFalse(o.candidates().get(0).isConfidentEnough(0.35), tail);
            Assert.assertTrue(Double.isNaN(o.confidence()), tail);
        }
    }

    @Test
    public void abstainOutOfRangeAndMalformedDecisionsAllAbstain() {
        for (String r : List.of("{\"decision\":\"ABSTAIN\",\"candidateIndex\":null,\"reason\":\"deleted\"}",
                "{\"decision\":\"SELECT\",\"candidateIndex\":16,\"reason\":\"x\"}",
                "{\"decision\":\"SELECT\",\"candidateIndex\":0,\"reason\":\"x\"}",
                "{\"decision\":\"SELECT\",\"candidateIndex\":null,\"reason\":\"x\"}",
                "{\"decision\":\"MAYBE\",\"candidateIndex\":2,\"reason\":\"x\"}")) {
            var o = HealingResponseParser.parseTier3Outcome(r, 15, true);
            Assert.assertTrue(o.candidates().isEmpty(), r);
            Assert.assertTrue(o.explicitAbstention(), r);
        }
    }

    @Test
    public void shortlistOnlyDropsFreeFormSelectorsFromLegacyAnswers() {
        String legacy = "{\"candidates\":[{\"candidate_index\":null,\"locator\":\"By.id(\\\"invented\\\")\",\"confidence\":0.95},"
                + "{\"candidate_index\":2,\"locator\":\"By.id(\\\"x\\\")\",\"confidence\":0.9}]}";
        var strict = HealingResponseParser.parseTier3Outcome(legacy, 15, true);
        Assert.assertEquals(strict.candidates().size(), 1);
        Assert.assertEquals(strict.candidates().get(0).getCandidateIndex(), 2);
        Assert.assertEquals(strict.candidates().get(0).getNewLocatorExpression(), "", "the locator text is dropped; the index is kept");
        var onlyFree = HealingResponseParser.parseTier3Outcome("{\"candidates\":[{\"locator\":\"By.id(\\\"invented\\\")\",\"confidence\":0.95}]}", 15, true);
        Assert.assertTrue(onlyFree.candidates().isEmpty());
        Assert.assertTrue(onlyFree.explicitAbstention());
        var lenient = HealingResponseParser.parseTier3Outcome(legacy, 15, false);
        Assert.assertEquals(lenient.candidates().size(), 2, "the legacy contract stays available when shortlist-only is off");
    }

    // ---------------- prompt ----------------
    @Test
    public void shortlistOnlySystemPromptOffersOnlySelectOrAbstain() {
        String sys = HealingPromptBuilder.buildSystemPrompt(false);
        Assert.assertTrue(sys.contains("\"SELECT\" | \"ABSTAIN\""));
        Assert.assertTrue(sys.contains("Never invent a selector"));
        Assert.assertFalse(sys.contains("Case B"), "no free-form selector case");
        System.setProperty("ai.tier3.shortlistOnly", "false");   // the removed switch has no effect any more
        Assert.assertEquals(HealingPromptBuilder.buildSystemPrompt(false), sys, "the shortlist-only contract is the only one");
        System.clearProperty("ai.tier3.shortlistOnly");
    }

    @Test
    public void coldStartHeaderStatesNoBaselineInsteadOfAPosterior() {
        HealingHints h = new HealingHints();
        h.setTier2TopCandidates(List.of(new HealingHints.Tier2Candidate(1, 4, "button", null, "Save", null, null, null, null, null, "main",
                0.0, 0.41, 0.41, Map.of())));
        String sec = HealingPromptBuilder.buildShortlistSection(h, false);
        Assert.assertTrue(sec.contains("cold-start (no baseline)"), sec);
        Assert.assertFalse(sec.contains("P_valid"), sec);
        Assert.assertTrue(HealingPromptBuilder.buildShortlistSection(h, true).contains("local posterior not computed"));
    }

    @Test
    public void minimizedHtmlIsCutAtALineBoundary() {
        StringBuilder html = new StringBuilder("<html><body><main>");
        for (int i = 0; i < 400; i++) html.append("<button id=\"b").append(i).append("\" class=\"c1 c2 c3 c4\">Button ").append(i).append("</button>");
        html.append("</main></body></html>");
        String dom = Ellithium.core.ai.sanitizers.DOMMinimizer.minimize(html.toString(), 2000);
        Assert.assertTrue(dom.endsWith("<!-- DOM truncated -->"), dom);
        String body = dom.substring(0, dom.lastIndexOf("\n<!-- DOM truncated -->"));
        Assert.assertTrue(body.endsWith(">"), "never cut inside a tag: ..." + body.substring(Math.max(0, body.length() - 80)));
    }

    @Test
    public void shortlistSectionPrintsScoresAndThePosterior() {
        HealingHints h = new HealingHints();
        h.setTier2TopCandidates(List.of(
                new HealingHints.Tier2Candidate(1, 4, "button", "By.id: save", "Save", "save", null, null, null, "btn", "main", 0.812, 0.774, 0.788, Map.of()),
                new HealingHints.Tier2Candidate(2, 9, "a", null, "Help", null, null, "/help", null, null, "footer", 0.120, 0.433, 0.310, Map.of())));
        h.setTier2Posterior(0.412);
        String sec = HealingPromptBuilder.buildShortlistSection(h);
        Assert.assertTrue(sec.contains("SHORTLIST (2 candidates"), sec);
        Assert.assertTrue(sec.contains("P_valid of the local top candidate = 0.412"), sec);
        Assert.assertTrue(sec.contains("s1=0.812 cos=0.774 fused=0.788"), sec);
        Assert.assertTrue(sec.contains("[2] <a>"), sec);
    }
}

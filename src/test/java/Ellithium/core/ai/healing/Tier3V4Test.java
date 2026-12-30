package Ellithium.core.ai.healing;

import Ellithium.core.ai.models.ElementFingerprint;
import Ellithium.core.ai.sanitizers.DOMMinimizer;
import com.google.gson.Gson;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;

/** Tier-3 v4: quota shortlist, candidate-first DOM packing, two-head contract, landmark-veto bypass. */
public class Tier3V4Test {

    // ---------------- quota shortlist ----------------

    @Test
    public void quotaShortlistIsDeduplicatedDeterministicAndInFusedOrder() {
        int n = 40;
        double[] cos = new double[n], s1 = new double[n], ctx = new double[n];
        for (int i = 0; i < n; i++) { cos[i] = 0.5 - i * 0.01; s1[i] = 0.5 - i * 0.01; ctx[i] = 0.0; }
        cos[30] = 0.99; cos[31] = 0.98;                // two cosine-only candidates far down the fused order
        s1[25] = 0.99;                                  // one s1-only candidate
        ctx[35] = 1.0; ctx[30] = 0.9;                   // context view: one new candidate, one already chosen by cosine
        int[] a = EnsembleHealer.selectTier3Shortlist(n, cos, s1, ctx, 15);
        int[] b = EnsembleHealer.selectTier3Shortlist(n, cos, s1, ctx, 15);
        Assert.assertEquals(a, b, "deterministic");
        Assert.assertEquals(a.length, 15);
        Assert.assertEquals(java.util.Arrays.stream(a).distinct().count(), 15L, "no duplicates");
        for (int i = 1; i < a.length; i++) Assert.assertTrue(a[i - 1] < a[i], "fused order kept (rank [1] = Tier-2 top)");
        for (int must : new int[]{0, 1, 2, 3, 4, 5, 25, 30, 31, 35}) Assert.assertTrue(java.util.Arrays.stream(a).anyMatch(x -> x == must), "missing " + must);
    }

    @Test
    public void smallPoolsKeepThePlainTopK() {
        double[] small = new double[9];
        Assert.assertEquals(EnsembleHealer.selectTier3Shortlist(9, small, small, small, 15), java.util.stream.IntStream.range(0, 9).toArray());
    }

    @Test
    public void contextScoreIsNeighbourJaccardPlusLandmark() {
        ElementFingerprint b = new Gson().fromJson("{\"tagName\":\"a\",\"landmark\":\"navigation\",\"neighborText\":\"Pricing plans teams\"}",
                ElementFingerprint.class);
        Assert.assertEquals(EnsembleHealer.tier3ContextScore(b, Map.of("neighbor_text", "pricing plans", "landmark", "navigation")), 2.0 / 3 + 0.25, 1e-9);
        Assert.assertEquals(EnsembleHealer.tier3ContextScore(b, Map.of("neighbor_text", "other words", "landmark", "main")), 0.0, 1e-9);
        Assert.assertEquals(EnsembleHealer.tier3ContextScore(null, Map.of("neighbor_text", "pricing")), 0.0, 1e-9);
    }

    // ---------------- candidate-first DOM ----------------

    @Test
    public void candidateFirstPacksRegionsThenBackfillsWithinTheCap() {
        String region = "<li class=\"card\"><h3>Business</h3><script>evil()</script><a href=\"/teams\" data-ell-candidate=\"1\" "
                + "aria-controls=\"menu-mx7fu3cbvhdow6f3k1e\" style=\"color:red\">Teams</a></li>";
        StringBuilder page = new StringBuilder("<html><body><nav id=\"top\">");
        for (int i = 0; i < 400; i++) page.append("<a href=\"/p").append(i).append("\">Link ").append(i).append("</a>");
        page.append("</nav></body></html>");
        String out = DOMMinimizer.packCandidateFirst(List.of(new DOMMinimizer.Region(List.of(1, 4), "section#offers", "Plans", region)),
                page.toString(), 15_000, 800);
        Assert.assertTrue(out.length() <= 15_000, "cap kept: " + out.length());
        Assert.assertTrue(out.startsWith("=== CANDIDATE REGIONS"), out.substring(0, 80));
        int r = out.indexOf("--- region of [1], [4] | landmark: section#offers | heading: \"Plans\" ---"), g = out.indexOf("=== PAGE (global minimized DOM) ===");
        Assert.assertTrue(r >= 0 && g > r, "regions first, then the global backfill");
        Assert.assertTrue(out.contains("data-ell-candidate=\"1\""), "candidate marked");
        Assert.assertFalse(out.contains("evil()") || out.contains("style=") || out.contains("mx7fu3cbvhdow6f3k1e"), "region cleaned: " + out.substring(0, 400));
        Assert.assertTrue(out.contains("Link 1"), "global DOM backfills the remaining budget");
        Assert.assertEquals(DOMMinimizer.packCandidateFirst(List.of(new DOMMinimizer.Region(List.of(1, 4), "section#offers", "Plans", region)),
                page.toString(), 15_000, 800), out, "deterministic");
    }

    @Test
    public void anOversizedRegionIsCutAtATagBoundary() {
        StringBuilder big = new StringBuilder("<div>");
        for (int i = 0; i < 200; i++) big.append("<span>item ").append(i).append("</span>");
        big.append("</div>");
        String out = DOMMinimizer.packCandidateFirst(List.of(new DOMMinimizer.Region(List.of(2), "", "", big.toString())), "", 15_000, 300);
        String body = out.substring(out.indexOf("---\n") + 4);
        Assert.assertTrue(body.contains("<!-- region truncated -->"));
        Assert.assertTrue(body.substring(0, body.indexOf(" <!-- region truncated -->")).endsWith(">"), "cut after a closed tag: " + body);
    }

    // ---------------- two-head contract ----------------

    @Test
    public void twoHeadAbstainCarriesTheBestCandidateAndConfidence() {
        var o = HealingResponseParser.parseTier3Outcome(
                "{\"decision\":\"ABSTAIN\",\"candidateIndex\":null,\"bestCandidateIndex\":3,\"confidence\":0.42,\"reason\":\"r\"}", 15, true);
        Assert.assertTrue(o.explicitAbstention() && o.candidates().isEmpty());
        Assert.assertEquals(o.bestCandidateIndex(), 3);
        Assert.assertEquals(o.confidence(), 0.42, 1e-12);
        var sel = HealingResponseParser.parseTier3Outcome(
                "{\"decision\":\"SELECT\",\"candidateIndex\":null,\"bestCandidateIndex\":2,\"confidence\":0.9,\"reason\":\"r\"}", 15, true);
        Assert.assertEquals(sel.candidates().size(), 1);
        Assert.assertEquals(sel.candidates().get(0).getCandidateIndex(), 2, "a SELECT that only filled the second head uses it");
        var bad = HealingResponseParser.parseTier3Outcome(
                "{\"decision\":\"ABSTAIN\",\"candidateIndex\":null,\"bestCandidateIndex\":99,\"confidence\":7,\"reason\":\"r\"}", 15, true);
        Assert.assertEquals(bad.bestCandidateIndex(), -1, "out-of-range best index dropped");
        Assert.assertTrue(Double.isNaN(bad.confidence()), "confidence outside [0,1] dropped");
        var v3 = HealingResponseParser.parseTier3Outcome("{\"decision\":\"ABSTAIN\",\"candidateIndex\":null,\"reason\":\"r\"}", 15, true);
        Assert.assertEquals(v3.bestCandidateIndex(), -1, "v3 answers still parse");
    }

    @Test
    public void promptSeparatesRewritesFromDeletions() {
        String v4 = HealingPromptBuilder.buildShortlistOnlySystemPrompt();
        Assert.assertTrue(v4.contains("bestCandidateIndex") && v4.contains("<a> became <button>") && v4.contains("the feature is gone"));
        Assert.assertEquals(HealingPromptBuilder.buildSystemPrompt(false), v4, "the shortlist-only prompt is the only Tier-3 system prompt");
    }

    // ---------------- landmark veto bypass ----------------

    @Test
    public void aShortlistSelectSkipsOnlyTheLandmarkVeto() {
        ElementFingerprint b = new Gson().fromJson("{\"tagName\":\"a\",\"landmark\":\"navigation\",\"text\":\"About\"}", ElementFingerprint.class);
        Map<String, Object> moved = Map.of("tag", "a", "landmark", "contentinfo", "text", "About");
        Assert.assertEquals(AISelfHealer.checkHardSemanticVetoes(b, moved, false), "hard-veto-opposing-landmark");
        Assert.assertNull(AISelfHealer.checkHardSemanticVetoes(b, moved, true), "a Tier-3 SELECT is not blocked by the landmark heuristic");
        ElementFingerprint login = new Gson().fromJson("{\"tagName\":\"button\",\"landmark\":\"navigation\",\"text\":\"Log in\"}", ElementFingerprint.class);
        Map<String, Object> logout = Map.of("tag", "button", "landmark", "contentinfo", "text", "Log out");
        Assert.assertEquals(AISelfHealer.checkHardSemanticVetoes(login, logout, true), "hard-veto-opposing-action", "every other veto still applies");
    }
}

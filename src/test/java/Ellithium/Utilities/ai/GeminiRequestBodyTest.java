package Ellithium.Utilities.ai;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.Map;

/** The generateContent bodies GeminiProvider sends: the Tier-3 decision request, and the plain request of every other AI feature. */
public class GeminiRequestBodyTest {
    private static boolean containsKey(JsonElement e, String key) {
        if (e == null || e.isJsonNull() || e.isJsonPrimitive()) return false;
        if (e.isJsonArray()) { for (JsonElement x : e.getAsJsonArray()) if (containsKey(x, key)) return true; return false; }
        JsonObject o = e.getAsJsonObject();
        if (o.has(key)) return true;
        for (Map.Entry<String, JsonElement> en : o.entrySet()) if (containsKey(en.getValue(), key)) return true;
        return false;
    }

    @Test
    public void tier3RequestFollowsTheGemini3Contract() {
        JsonObject b = GeminiProvider.buildRequestBody("gemini-3.8-flash", "SYS", "USER", "LOW", true);
        JsonObject gen = b.getAsJsonObject("generationConfig");
        Assert.assertEquals(gen.getAsJsonObject("thinkingConfig").get("thinkingLevel").getAsString(), "LOW");
        Assert.assertEquals(gen.get("maxOutputTokens").getAsInt(), 4096, "thinking + answer share the cap");
        Assert.assertEquals(gen.get("responseMimeType").getAsString(), "application/json");
        JsonObject schema = gen.getAsJsonObject("responseSchema");
        Assert.assertEquals(schema.getAsJsonObject("properties").getAsJsonObject("decision").getAsJsonArray("enum").toString(), "[\"SELECT\",\"ABSTAIN\"]");
        Assert.assertTrue(schema.getAsJsonObject("properties").getAsJsonObject("candidateIndex").get("nullable").getAsBoolean());
        for (String f : new String[]{"decision", "candidateIndex", "bestCandidateIndex", "confidence", "reason"})
            Assert.assertTrue(schema.getAsJsonArray("required").toString().contains("\"" + f + "\""), "schema requires " + f);
        for (String sampling : new String[]{"temperature", "topP", "topK", "thinkingBudget", "candidateCount"})
            Assert.assertFalse(containsKey(b, sampling), "sampling parameter sent to a Gemini 3 model: " + sampling);
        Assert.assertEquals(b.getAsJsonObject("systemInstruction").getAsJsonArray("parts").get(0).getAsJsonObject().get("text").getAsString(), "SYS");
        Assert.assertEquals(GeminiProvider.buildRequestBody("gemini-3.8-flash", "S", "U", "MEDIUM", true)
                .getAsJsonObject("generationConfig").get("maxOutputTokens").getAsInt(), 8192);
        Assert.assertEquals(GeminiProvider.buildRequestBody("gemini-3.8-flash", "S", "U", "HIGH", true)
                .getAsJsonObject("generationConfig").get("maxOutputTokens").getAsInt(), 8192);
    }

    @Test
    public void unsupportedThinkingLevelsAreRejectedBeforeAnyRequestIsBuilt() {
        Assert.assertThrows(IllegalArgumentException.class, () -> GeminiProvider.buildRequestBody("gemini-3.8-flash", "S", "U", "MINIMAL", true));
        Assert.assertThrows(IllegalArgumentException.class, () -> GeminiProvider.buildRequestBody("gemini-3.8-flash", "S", "U", "EXTREME", true));
    }

    @Test
    public void generalRequestsKeepTheModelDefaults() {
        JsonObject g3 = GeminiProvider.buildGeneralRequestBody("gemini-3.1-flash-lite", "S", "U").getAsJsonObject("generationConfig");
        Assert.assertFalse(g3.has("thinkingConfig"), "no Tier-3 thinking level on general requests");
        Assert.assertFalse(g3.has("maxOutputTokens"), "no Tier-3 output cap on general requests");
        Assert.assertFalse(g3.has("responseSchema"), "general requests are not schema-constrained");
        Assert.assertFalse(g3.has("temperature"), "Gemini 3 keeps its own sampling defaults");
        JsonObject old = GeminiProvider.buildGeneralRequestBody("gemini-2.0-flash", "S", "U").getAsJsonObject("generationConfig");
        Assert.assertEquals(old.get("temperature").getAsDouble(), 0.0, "older models keep temperature 0 as before");
        Assert.assertEquals(old.entrySet().size(), 1);
    }

    @Test
    public void defaultModelIsTheShippedOneAndTheKeyNeverEntersTheBody() {
        GeminiProvider p = new GeminiProvider(null, "SECRET-TEST-KEY-123", null);
        Assert.assertEquals(p.getModelName(), "gemini-3.1-flash-lite");
        Assert.assertFalse(GeminiProvider.buildRequestBody(p.getModelName(), "S", "U", "LOW", true).toString().contains("SECRET-TEST-KEY-123"));
        Assert.assertFalse(GeminiProvider.buildGeneralRequestBody(p.getModelName(), "S", "U").toString().contains("SECRET-TEST-KEY-123"));
    }
}

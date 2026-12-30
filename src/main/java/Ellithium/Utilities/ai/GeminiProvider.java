package Ellithium.Utilities.ai;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;

public class GeminiProvider implements LLMProvider {
    /** Model used when none is configured: the one the shipped ai-config.properties names. */
    private static final String DEFAULT_MODEL = "gemini-3.1-flash-lite";

    /**
     * The generateContent request body. For Gemini 3 models: {@code thinkingConfig.thinkingLevel} LOW / MEDIUM / HIGH (MINIMAL is
     * rejected before any request is built), {@code maxOutputTokens} 4096 for LOW and 8192 otherwise (the cap covers thinking AND answer
     * tokens), no sampling parameters. {@code structured} adds the JSON MIME type and the Tier-3 decision schema. Older models keep
     * temperature 0. The API key is never part of the body.
     */
    static JsonObject buildRequestBody(String model, String systemPrompt, String userPrompt, String thinkingLevel, boolean structured) {
        String m = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
        if (m.startsWith("models/")) m = m.substring("models/".length());
        boolean gemini3 = m.startsWith("gemini-3");
        String level = thinkingLevel == null || thinkingLevel.isBlank() ? "LOW" : thinkingLevel.trim().toUpperCase(java.util.Locale.ROOT);
        if (gemini3 && !(level.equals("LOW") || level.equals("MEDIUM") || level.equals("HIGH")))
            throw new IllegalArgumentException("thinkingLevel " + level + " is not allowed for " + m + " (use LOW, MEDIUM or HIGH)");
        JsonObject payload = new JsonObject();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            JsonObject sysPart = new JsonObject(); sysPart.addProperty("text", systemPrompt);
            JsonArray sysParts = new JsonArray(); sysParts.add(sysPart);
            JsonObject sys = new JsonObject(); sys.add("parts", sysParts);
            payload.add("systemInstruction", sys);
        }
        JsonObject usrPart = new JsonObject(); usrPart.addProperty("text", userPrompt == null ? "" : userPrompt);
        JsonArray usrParts = new JsonArray(); usrParts.add(usrPart);
        JsonObject usr = new JsonObject(); usr.addProperty("role", "user"); usr.add("parts", usrParts);
        JsonArray contents = new JsonArray(); contents.add(usr);
        payload.add("contents", contents);
        JsonObject gen = new JsonObject();
        if (gemini3) {
            gen.addProperty("maxOutputTokens", level.equals("LOW") ? 4096 : 8192);
            JsonObject thinking = new JsonObject(); thinking.addProperty("thinkingLevel", level);
            gen.add("thinkingConfig", thinking);
        } else {
            gen.addProperty("temperature", 0.0);
            gen.addProperty("maxOutputTokens", 4096);
        }
        if (structured) {
            gen.addProperty("responseMimeType", "application/json");
            gen.add("responseSchema", Tier3DecisionSchema.gemini());
        }
        payload.add("generationConfig", gen);
        return payload;
    }

    @Override
    public String askStructured(String systemPrompt, String userPrompt) {
        return send(buildRequestBody(model, systemPrompt, userPrompt, Ellithium.core.ai.config.AIConfigLoader.getTier3ThinkingLevel(), true));
    }

    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient httpClient;
    private final ProviderHttp.Gate gate = new ProviderHttp.Gate("Gemini API");

    public GeminiProvider(String baseUrl, String apiKey, String model) {
        this.baseUrl = (baseUrl == null || baseUrl.isEmpty()) ? "https://generativelanguage.googleapis.com/v1beta/" : baseUrl;
        this.apiKey = apiKey;
        this.model = (model == null || model.isEmpty()) ? DEFAULT_MODEL : model;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(60))
                .build();
    }

    @Override
    public String ask(String prompt) {
        return ask("You are an expert Automation QA Engineer.", prompt);
    }

    @Override
    public String ask(String systemPrompt, String userPrompt) {
        // general requests (test data, page objects, analysis) keep the model's own defaults: no Tier-3 thinking level, no output cap
        return send(buildGeneralRequestBody(model, systemPrompt, userPrompt));
    }

    /** A plain generateContent body: older models keep temperature 0 (as before Tier 3 existed); Gemini 3 models get no sampling override. */
    static JsonObject buildGeneralRequestBody(String model, String systemPrompt, String userPrompt) {
        JsonObject payload = buildRequestBody(model, systemPrompt, userPrompt, "LOW", false);
        String m = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
        if (m.startsWith("models/")) m = m.substring("models/".length());
        JsonObject gen = new JsonObject();
        if (!m.startsWith("gemini-3")) gen.addProperty("temperature", 0.0);
        payload.add("generationConfig", gen);
        return payload;
    }

    private String send(JsonObject payload) {
        if (!gate.mayCall()) return null;
        try {
            String url = baseUrl;
            if (!url.endsWith("/")) url += "/";
            // Check if model name already starts with models/
            String modelPath = model.startsWith("models/") ? model : "models/" + model;
            url += modelPath + ":generateContent";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .timeout(ProviderHttp.requestTimeout(120_000L))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            gate.note(response);

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonObject jsonResponse = JsonParser.parseString(response.body()).getAsJsonObject();
                if (jsonResponse.has("candidates") && jsonResponse.get("candidates").isJsonArray()) {
                    JsonArray candidates = jsonResponse.getAsJsonArray("candidates");
                    if (!candidates.isEmpty()) {
                        JsonObject candidate = candidates.get(0).isJsonObject() ? candidates.get(0).getAsJsonObject() : null;
                        JsonObject content = candidate != null && candidate.has("content") && candidate.get("content").isJsonObject()
                                ? candidate.getAsJsonObject("content") : null;
                        JsonArray parts = content != null && content.has("parts") && content.get("parts").isJsonArray()
                                ? content.getAsJsonArray("parts") : null;
                        if (parts != null) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < parts.size(); i++) {
                                JsonElement partElem = parts.get(i);
                                if (partElem != null && partElem.isJsonObject()) {
                                    JsonObject part = partElem.getAsJsonObject();
                                    if (part.has("text") && !part.get("text").isJsonNull()) {
                                        sb.append(part.get("text").getAsString());
                                    }
                                }
                            }
                            if (!sb.isEmpty()) return ProviderHttp.stripMarkdownFences(sb.toString());
                        }
                        String finishReason = candidate != null && candidate.has("finishReason") && !candidate.get("finishReason").isJsonNull()
                                ? candidate.get("finishReason").getAsString() : "";
                        if (!finishReason.isEmpty() && !"STOP".equalsIgnoreCase(finishReason)) {
                            Reporter.log("Gemini API returned no text (finishReason=" + finishReason + ") — switch to DEBUG for full response", LogLevel.ERROR);
                            Reporter.log("Gemini API body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                            return null;
                        }
                    }
                }
                Reporter.log("Gemini API returned empty response (HTTP 200) — switch to DEBUG for full response", LogLevel.ERROR);
                Reporter.log("Gemini API empty body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                return null;
            } else {
                Reporter.log("Gemini API Error: HTTP " + response.statusCode() + " — switch to DEBUG for full response", LogLevel.ERROR);
                Reporter.log("Gemini API error body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                return null;
            }
        } catch (java.net.http.HttpTimeoutException e) {
            Reporter.log("Gemini API Error: request timed out", LogLevel.ERROR);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();   // the heal gave up on this call: keep the interrupt for the caller
            return null;
        } catch (Exception e) {
            Reporter.log("Failed to communicate with Gemini API: " + e.getMessage(), LogLevel.ERROR);
            return null;
        }
    }

    @Override
    public String askWithVision(String prompt, byte[] screenshot) {
        if (!gate.mayCall()) return null;
        try {
            JsonObject payload = new JsonObject();
            JsonArray contents = new JsonArray();
            JsonObject userContent = new JsonObject();
            userContent.addProperty("role", "user");

            JsonArray parts = new JsonArray();
            JsonObject textPart = new JsonObject();
            textPart.addProperty("text", prompt);
            parts.add(textPart);

            String base64Image = Base64.getEncoder().encodeToString(screenshot);
            JsonObject inlineData = new JsonObject();
            inlineData.addProperty("mimeType", "image/png");
            inlineData.addProperty("data", base64Image);
            JsonObject inlinePart = new JsonObject();
            inlinePart.add("inlineData", inlineData);
            parts.add(inlinePart);

            userContent.add("parts", parts);
            contents.add(userContent);
            payload.add("contents", contents);

            JsonObject generationConfig = new JsonObject();
            if (!model.replace("models/", "").startsWith("gemini-3")) generationConfig.addProperty("temperature", 0.0);
            payload.add("generationConfig", generationConfig);

            String url = baseUrl;
            if (!url.endsWith("/")) url += "/";
            String modelPath = model.startsWith("models/") ? model : "models/" + model;
            url += modelPath + ":generateContent";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                    .timeout(ProviderHttp.requestTimeout(120_000L))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            gate.note(response);

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                JsonObject jsonResponse = JsonParser.parseString(response.body()).getAsJsonObject();
                if (jsonResponse.has("candidates") && jsonResponse.get("candidates").isJsonArray()) {
                    JsonArray candidates = jsonResponse.getAsJsonArray("candidates");
                    if (!candidates.isEmpty()) {
                        JsonObject candidate = candidates.get(0).isJsonObject() ? candidates.get(0).getAsJsonObject() : null;
                        JsonObject content = candidate != null && candidate.has("content") && candidate.get("content").isJsonObject()
                                ? candidate.getAsJsonObject("content") : null;
                        JsonArray respParts = content != null && content.has("parts") && content.get("parts").isJsonArray()
                                ? content.getAsJsonArray("parts") : null;
                        if (respParts != null) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < respParts.size(); i++) {
                                JsonElement partElem = respParts.get(i);
                                if (partElem != null && partElem.isJsonObject()) {
                                    JsonObject part = partElem.getAsJsonObject();
                                    if (part.has("text") && !part.get("text").isJsonNull()) {
                                        sb.append(part.get("text").getAsString());
                                    }
                                }
                            }
                            if (!sb.isEmpty()) return ProviderHttp.stripMarkdownFences(sb.toString());
                        }
                        String finishReason = candidate != null && candidate.has("finishReason") && !candidate.get("finishReason").isJsonNull()
                                ? candidate.get("finishReason").getAsString() : "";
                        if (!finishReason.isEmpty() && !"STOP".equalsIgnoreCase(finishReason)) {
                            Reporter.log("Gemini Vision API returned no text (finishReason=" + finishReason + ") — switch to DEBUG for full response", LogLevel.ERROR);
                            Reporter.log("Gemini Vision API body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                            return null;
                        }
                    }
                }
                Reporter.log("Gemini Vision API returned empty response (HTTP 200) — switch to DEBUG for full response", LogLevel.ERROR);
                Reporter.log("Gemini Vision API empty body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                return null;
            } else {
                Reporter.log("Gemini Vision API Error: HTTP " + response.statusCode() + " — switch to DEBUG for full response", LogLevel.ERROR);
                Reporter.log("Gemini Vision API error body: " + ProviderHttp.clip(response.body()), LogLevel.DEBUG);
                return null;
            }
        } catch (java.net.http.HttpTimeoutException e) {
            Reporter.log("Gemini Vision API Error: request timed out", LogLevel.ERROR);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            Reporter.log("Failed to communicate with Gemini API: " + e.getMessage(), LogLevel.ERROR);
            return null;
        }
    }

    @Override
    public boolean supportsVision() {
        return true;
    }

    @Override
    public String getModelName() {
        return model;
    }

}

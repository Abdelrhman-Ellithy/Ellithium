package Ellithium.core.ai.config;

import Ellithium.Utilities.ai.HealingStrategy;
import Ellithium.Utilities.helpers.PropertyHelper;
import Ellithium.config.management.ConfigContext;
import Ellithium.core.logging.LogLevel;
import Ellithium.core.logging.Logger;
import Ellithium.core.reporting.Reporter;

/**
 * Reads AI-related configuration from Ellithium's standard {@code ai-config.properties} file.
 */
public class AIConfigLoader {

    private static HealingStrategy healingStrategy    = HealingStrategy.DISABLED;
    private static double confidenceThreshold         = 0.80;   // defaults = the shipped ai-config.properties
    private static double healingStoreThreshold       = 0.75;
    private static int    maxCandidates               = 3;
    private static String llmProviderName             = "";
    private static String llmApiKey                   = "";
    private static String llmModel                    = "";
    private static String llmBaseUrl                  = "";
    private static String llmProviderClass            = "";
    private static ExecutionMode executionMode        = ExecutionMode.CI;
    private static boolean visionRcaEnabled           = false;
    private static double  onnxSimilarityThreshold    = 0.70;
    private static int     onnxMaxCandidates          = 60;
    private static double  tier3BaselineMatchFloor    = 0.10;
    private static int     onnxHardCandidateLimit     = 300;
    private static int     baselineTtlDays            = 30;
    private static double  semanticFallbackScore      = 0.65;
    private static boolean visionAllowMobile          = false;
    private static boolean visionAllowWeb             = false;
    private static boolean liveAllowCrossOriginNavigate = true;
    private static int     llmHealMaxWaitMs           = 15_000;
    private static int     llmMaxRetries              = 3;
    private static int     telemetryMaxRecords        = 100_000;
    private static boolean tier1Enabled               = true;
    private static boolean tier2Enabled               = true;
    private static boolean tier3Enabled               = false;  // the LLM tier is opt-in (needs a provider and key)
    private static boolean tier3FallbackToTier2Top1   = false;
    private static boolean tier3IncludeExecutionTrace = true;
    private static int     ciHealAlertThreshold       = -1;
    private static int     baselineMaxLocators        = 0;
    private static boolean healOnWaitsEnabled         = true;
    private static boolean failOnSuspectHeal          = true;
    private static int     onnxInitMaxWaitMs          = 30_000;
    private static double  ambiguityMargin            = 0.04;
    private static String  gateMode                   = "bayes";
    private static double  gateAbsentPrior            = 0.02;
    private static double  gateWrongCost              = 3.0;
    private static String  tier3ThinkingLevel         = "LOW";

    private static volatile boolean initialized = false;

    public enum ExecutionMode {
        LOCAL,
        CI,
        PROPOSAL_ONLY
    }

    public static synchronized void initialize() {
        if (initialized) return;
        try {
            String p = ConfigContext.getAiFilePath();

            healingStrategy       = parseEnum(p, "ai.healing.strategy", HealingStrategy.class, healingStrategy);
            confidenceThreshold   = clamp01("ai.healing.confidenceThreshold",
                    parseDouble(p, "ai.healing.confidenceThreshold", confidenceThreshold));
            healingStoreThreshold = clamp01("ai.healing.storeThreshold",
                    parseDouble(p, "ai.healing.storeThreshold", healingStoreThreshold));

            int mc = parseInt(p, "ai.healing.maxCandidates", maxCandidates);
            if (mc >= 1 && mc <= 10) maxCandidates = mc;
            else Logger.warn("ai.healing.maxCandidates must be between 1-10. Using " + maxCandidates + ".");

            llmProviderName  = getPropertyOrDefault(p, "ai.llm.provider", "");
            String rawKey    = getPropertyOrDefault(p, "ai.llm.apiKey", "");
            if (rawKey.contains("${")) {
                Logger.warn("ai.llm.apiKey contains an unresolved placeholder '" + rawKey
                        + "' — set the corresponding environment variable. LLM healing disabled.");
                rawKey = "";
            }
            llmApiKey        = rawKey;
            llmModel         = getPropertyOrDefault(p, "ai.llm.model", "");
            llmBaseUrl       = getPropertyOrDefault(p, "ai.llm.baseUrl", "");
            llmProviderClass = getPropertyOrDefault(p, "ai.llm.providerClass", "");

            executionMode    = parseEnum(p, "ai.execution.mode", ExecutionMode.class, executionMode);
            visionRcaEnabled = parseBool(p, "ai.vision.rca.enabled", visionRcaEnabled);

            onnxSimilarityThreshold     = parseDouble(p, "ai.onnx.similarityThreshold", onnxSimilarityThreshold);
            onnxMaxCandidates           = parseInt(p, "ai.onnx.maxCandidates", onnxMaxCandidates);
            onnxHardCandidateLimit      = parseInt(p, "ai.onnx.hardCandidateLimit", onnxHardCandidateLimit);
            tier3BaselineMatchFloor     = parseDouble(p, "ai.healing.tier3BaselineMatchFloor", tier3BaselineMatchFloor);
            visionAllowMobile           = parseBool(p, "ai.vision.allowMobile", visionAllowMobile);
            visionAllowWeb              = parseBool(p, "ai.vision.allowWeb", visionAllowWeb);
            liveAllowCrossOriginNavigate = parseBool(p, "ai.live.allowCrossOriginNavigate", liveAllowCrossOriginNavigate);
            baselineTtlDays             = parseInt(p, "ai.healing.baselineTtlDays", baselineTtlDays);
            semanticFallbackScore       = parseDouble(p, "ai.healing.semanticFallbackScore", semanticFallbackScore);
            llmHealMaxWaitMs            = parseInt(p, "ai.llm.healMaxWaitMs", llmHealMaxWaitMs);
            llmMaxRetries               = parseInt(p, "ai.llm.maxRetries", llmMaxRetries);
            telemetryMaxRecords         = parseInt(p, "ai.telemetry.maxRecords", telemetryMaxRecords);
            tier1Enabled                = parseBool(p, "ai.tier1.enabled", tier1Enabled);
            tier2Enabled                = parseBool(p, "ai.tier2.enabled", tier2Enabled);
            tier3Enabled                = parseBool(p, "ai.tier3.enabled", tier3Enabled);
            tier3FallbackToTier2Top1    = parseBool(p, "ai.tier3.fallbackToTier2Top1", false);
            tier3IncludeExecutionTrace  = parseBool(p, "ai.tier3.includeExecutionTrace", tier3IncludeExecutionTrace);
            ciHealAlertThreshold        = parseInt(p, "ai.healing.ciAlertThreshold", ciHealAlertThreshold);
            baselineMaxLocators         = parseInt(p, "ai.healing.baselineMaxLocators", baselineMaxLocators);
            healOnWaitsEnabled          = parseBool(p, "ai.healing.waits.enabled", healOnWaitsEnabled);
            failOnSuspectHeal           = parseBool(p, "ai.healing.failOnSuspectHeal", failOnSuspectHeal);
            onnxInitMaxWaitMs           = parseInt(p, "ai.onnx.initMaxWaitMs", onnxInitMaxWaitMs);
            ambiguityMargin             = clamp("ai.healing.ambiguityMargin",
                    parseDouble(p, "ai.healing.ambiguityMargin", ambiguityMargin), 0.0, 0.5);
            String gm                   = raw(p, "ai.gate.mode");
            if (gm != null && !gm.isBlank()) gateMode = gm.trim();
            gateAbsentPrior             = clamp("ai.gate.absentPrior",
                    parseDouble(p, "ai.gate.absentPrior", gateAbsentPrior), 0.0, 0.99);
            gateWrongCost               = clamp("ai.gate.wrongCost",
                    parseDouble(p, "ai.gate.wrongCost", gateWrongCost), 0.01, 100.0);
            String tl                   = raw(p, "ai.tier3.thinkingLevel");
            if (tl != null && !tl.isBlank()) tier3ThinkingLevel = tl.trim();

            initialized = true;
            Reporter.log("AI Config loaded | Strategy: " + healingStrategy
                    + " | Mode: " + executionMode
                    + " | Vision RCA: " + (visionRcaEnabled ? "ENABLED" : "DISABLED")
                    + " | Provider: " + llmProviderName, LogLevel.INFO_YELLOW);

        } catch (Exception e) {
            Logger.warn("Could not load AI config from ai-config.properties. AI features disabled. Error: " + e.getMessage());
        }
    }

    private static String getPropertyOrDefault(String configPath, String key, String defaultValue) {
        String value = raw(configPath, key);
        return (value != null && !value.isEmpty()) ? value : defaultValue;
    }

    private static String raw(String configPath, String key) {
        String value = PropertyHelper.getDataFromProperties(configPath, key);
        return (value != null) ? resolveEnvironmentVariables(value).trim() : null;
    }

    private static double parseDouble(String configPath, String key, double def) {
        String v = raw(configPath, key);
        if (v == null || v.isEmpty()) return def;
        try { return Double.parseDouble(v); }
        catch (NumberFormatException e) { Logger.warn("Invalid " + key + ": " + v + ". Using " + def + "."); return def; }
    }

    private static int parseInt(String configPath, String key, int def) {
        String v = raw(configPath, key);
        if (v == null || v.isEmpty()) return def;
        try { return Integer.parseInt(v); }
        catch (NumberFormatException e) { Logger.warn("Invalid " + key + ": " + v + ". Using " + def + "."); return def; }
    }

    private static boolean parseBool(String configPath, String key, boolean def) {
        String v = raw(configPath, key);
        return (v == null || v.isEmpty()) ? def : Boolean.parseBoolean(v);
    }

    private static double clamp01(String key, double v) {
        if (v < 0.0 || v > 1.0) {
            Logger.warn(key + "=" + v + " is outside [0.0, 1.0] — clamped.");
            return Math.max(0.0, Math.min(1.0, v));
        }
        return v;
    }

    private static double clamp(String key, double v, double min, double max) {
        if (v < min || v > max) {
            Logger.warn(key + "=" + v + " is outside [" + min + ", " + max + "] — clamped.");
            return Math.max(min, Math.min(max, v));
        }
        return v;
    }

    private static <E extends Enum<E>> E parseEnum(String configPath, String key, Class<E> type, E def) {
        String v = raw(configPath, key);
        if (v == null || v.isEmpty()) return def;
        try { return Enum.valueOf(type, v.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { Logger.warn("Invalid " + key + ": " + v + ". Using " + def + "."); return def; }
    }

    private static String resolveEnvironmentVariables(String value) {
        if (value == null || value.isEmpty()) return value;
        if (value.contains("${") && value.contains("}")) {
            String resolvedValue = value;
            int startIndex = 0;
            while ((startIndex = resolvedValue.indexOf("${", startIndex)) != -1) {
                int endIndex = resolvedValue.indexOf("}", startIndex);
                if (endIndex == -1) break;
                String placeholder = resolvedValue.substring(startIndex, endIndex + 1);
                String envVarName  = resolvedValue.substring(startIndex + 2, endIndex);
                String envVarValue = System.getenv(envVarName);
                if (envVarValue == null) {
                    Logger.warn("Environment variable '" + envVarName + "' not found. Using placeholder as-is.");
                    envVarValue = placeholder;
                }
                resolvedValue = resolvedValue.replace(placeholder, envVarValue);
                startIndex += envVarValue.length();
            }
            return resolvedValue;
        }
        return value;
    }

    /** System property selecting the Tier-2 scoring mode: {@code hybrid} (default) or {@code semantic-only}. */
    public static final String SCORING_MODE_PROPERTY = "ellithium.ai.scoring.mode";

    /** {@code -Dai.fusion.mode=linear|lgbm|logistic}. {@code linear} (default) is the unchanged hand-tuned fusion; the others use a learned monotone ranker. */
    public static String getFusionMode() {
        // default: the corpus-fitted parametric ranker; linear / lgbm / logistic are ablation flags
        String m = System.getProperty("ai.fusion.mode", "parametric").trim().toLowerCase(java.util.Locale.ROOT);
        return (m.equals("lgbm") || m.equals("logistic") || m.equals("parametric")) ? m : "linear";
    }

    /**
     * {@code -Dai.model.version=v2|v3}, default {@code v3} (the shipped v3.1 model): v3 appends the structured text suffix (AttrBag words, landmark,
     * heading, parent, near) to queries and documents and drops the action token for actionless queries. {@code v2} reproduces the v2 text
     * schema exactly and must only be used with a v2 model file.
     */
    public static String getModelVersion() {
        return "v2".equalsIgnoreCase(System.getProperty("ai.model.version", "v3").trim()) ? "v2" : "v3";
    }

    /** True when only the semantic (embedding) signal is used; symbolic fusion and vetoes are skipped. */
    public static boolean isSemanticOnlyScoring() {
        return "semantic-only".equalsIgnoreCase(System.getProperty(SCORING_MODE_PROPERTY, "hybrid").trim());
    }

    public static HealingStrategy getHealingStrategy()          { return healingStrategy; }
    public static double getConfidenceThreshold()               { return confidenceThreshold; }
    public static double getHealingStoreThreshold()             { return healingStoreThreshold; }
    public static String getLlmProviderName()                   { return llmProviderName; }
    public static String getLlmApiKey()                         { return llmApiKey; }
    public static String getLlmModel()                          { return llmModel; }
    public static String getLlmBaseUrl()                        { return llmBaseUrl; }
    public static String getLlmProviderClass()                  { return llmProviderClass; }
    public static ExecutionMode getExecutionMode()              { return executionMode; }
    public static boolean isCI()                                { return executionMode == ExecutionMode.CI; }
    public static boolean isProposalMode()                      { return executionMode == ExecutionMode.PROPOSAL_ONLY; }
    public static double getAmbiguityMargin()                   { return ambiguityMargin; }

    /**
     * Warm-baseline Tier-2 accept rule: {@code bayes} (default) accepts when the calibrated posterior that the returned element is the target
     * clears {@code c / (1 + c)}; {@code rectangle} keeps the legacy threshold + margin check (ablation). A system property overrides the file.
     */
    public static String getGateMode() {
        String m = System.getProperty("ai.gate.mode", gateMode).trim().toLowerCase(java.util.Locale.ROOT);
        return m.equals("rectangle") ? "rectangle" : "bayes";
    }

    /** Expected share of heal requests whose target no longer exists (pi in [0, 0.99]); 0 = the target always exists. */
    public static double getGateAbsentPrior() {
        String v = System.getProperty("ai.gate.absentPrior");
        return v == null ? gateAbsentPrior : clamp("ai.gate.absentPrior", parseDoubleSafe(v, gateAbsentPrior), 0.0, 0.99);
    }

    /** Cost of one wrong heal measured in correct heals (c in [0.01, 100]); higher = more abstention. */
    public static double getGateWrongCost() {
        String v = System.getProperty("ai.gate.wrongCost");
        return v == null ? gateWrongCost : clamp("ai.gate.wrongCost", parseDoubleSafe(v, gateWrongCost), 0.01, 100.0);
    }

    private static boolean sysBool(String key, boolean fileValue) {
        String v = System.getProperty(key);
        return v == null ? fileValue : Boolean.parseBoolean(v.trim());
    }

    private static int sysInt(String key, int fileValue, int min, int max) {
        String v = System.getProperty(key);
        int x = fileValue;
        if (v != null) { try { x = Integer.parseInt(v.trim()); } catch (Exception ignored) { } }
        return Math.max(min, Math.min(max, x));
    }

    /** Reasoning depth requested from the LLM: LOW, MEDIUM or HIGH (default LOW). */
    private static final java.util.concurrent.atomic.AtomicBoolean THINKING_LEVEL_WARNED = new java.util.concurrent.atomic.AtomicBoolean();

    public static String getTier3ThinkingLevel() {
        String level = System.getProperty("ai.tier3.thinkingLevel", tier3ThinkingLevel).trim().toUpperCase(java.util.Locale.ROOT);
        if (level.equals("LOW") || level.equals("MEDIUM") || level.equals("HIGH")) return level;
        // was passed through and rejected by the provider on every heal: warn once and use the default
        if (THINKING_LEVEL_WARNED.compareAndSet(false, true)) {
            Reporter.log("[AI CONFIG] ai.tier3.thinkingLevel '" + level + "' is not LOW, MEDIUM or HIGH — using LOW", LogLevel.WARN);
        }
        return "LOW";
    }

    private static double parseDoubleSafe(String v, double def) {
        try { return Double.parseDouble(v.trim()); } catch (Exception e) { return def; }
    }
    public static boolean isVisionRcaEnabled()                  { return visionRcaEnabled; }
    public static int    getMaxCandidates()                     { return maxCandidates; }
    public static double getOnnxSimilarityThreshold()           { return onnxSimilarityThreshold; }
    public static int    getOnnxMaxCandidates()                 { return onnxMaxCandidates; }
    public static int    getOnnxHardCandidateLimit()            { return onnxHardCandidateLimit; }
    public static boolean isVisionAllowedOnMobile()             { return visionAllowMobile; }
    public static boolean isVisionAllowedOnWeb()                { return visionAllowWeb; }
    public static boolean isLiveCrossOriginNavigateAllowed()    { return liveAllowCrossOriginNavigate; }
    public static int    getBaselineTtlDays()                   { return baselineTtlDays; }
    public static double getSemanticFallbackScore()             { return semanticFallbackScore; }
    /** Per-attempt LLM wait budget (ms); a system property overrides the file so a run can align it with its provider's own deadline. */
    public static int    getLlmHealMaxWaitMs()                  { return sysInt("ai.llm.healMaxWaitMs", llmHealMaxWaitMs, 1_000, 600_000); }
    /** LLM attempts per heal; a system property overrides the file (set 1 when the provider already retries across keys). */
    public static int    getLlmMaxRetries()                     { return sysInt("ai.llm.maxRetries", llmMaxRetries, 1, 10); }
    public static int    getTelemetryMaxRecords()               { return telemetryMaxRecords; }
    public static double getTier3BaselineMatchFloor()           { return tier3BaselineMatchFloor; }
    public static boolean isTier1Enabled()                      { return tier1Enabled; }
    public static boolean isTier2Enabled()                      { return tier2Enabled; }
    public static boolean isTier3Enabled()                      { return tier3Enabled; }
    public static boolean isTier3FallbackToTier2Top1()          { return tier3FallbackToTier2Top1; }
    public static boolean isTier3ExecutionTraceIncluded()       { return tier3IncludeExecutionTrace; }
    public static void setTier1Enabled(boolean enabled)         { tier1Enabled = enabled; }
    public static void setTier2Enabled(boolean enabled)         { tier2Enabled = enabled; }
    public static void setTier3Enabled(boolean enabled)         { tier3Enabled = enabled; }
    public static void setTier3FallbackToTier2Top1(boolean enabled)    { tier3FallbackToTier2Top1 = enabled; }
    public static void setTier3ExecutionTraceIncluded(boolean enabled) { tier3IncludeExecutionTrace = enabled; }
    public static void setOnnxSimilarityThreshold(double threshold) { onnxSimilarityThreshold = clamp01("ai.onnx.similarityThreshold", threshold); }
    public static void setConfidenceThreshold(double threshold) { confidenceThreshold = clamp01("ai.healing.confidenceThreshold", threshold); }
    public static void setAmbiguityMargin(double margin)        { ambiguityMargin = clamp("ai.healing.ambiguityMargin", margin, 0.0, 0.5); }
    public static void setOnnxHardCandidateLimit(int limit)     { onnxHardCandidateLimit = Math.max(50, limit); }
    public static void setOnnxMaxCandidates(int limit)          { onnxMaxCandidates = Math.max(10, limit); }
    public static int    getCiHealAlertThreshold()              { return ciHealAlertThreshold; }
    public static int    getBaselineMaxLocators()               { return baselineMaxLocators; }
    /** Default for whether explicit wait methods heal on timeout (per-call boolean overrides this). */
    public static boolean isHealOnWaitsEnabled()                { if (!initialized) initialize(); return healOnWaitsEnabled; }
    /** Whether tests that fail after using a healed locator are marked as suspect false-heals and failed hard. */
    public static boolean isFailOnSuspectHeal()                 { if (!initialized) initialize(); return failOnSuspectHeal; }
    /** Max time Tier 2 healing waits for an in-progress async model load before falling back. */
    public static int    getOnnxInitMaxWaitMs()                 { if (!initialized) initialize(); return onnxInitMaxWaitMs; }

    // ── Grouped config views ──────────────────────────────────────────────────

    public record LlmConfig(
            String providerName,
            String apiKey,
            String model,
            String baseUrl,
            String providerClass,
            int    maxWaitMs,
            int    maxRetries
    ) {}

    public record ThresholdConfig(
            double confidence,
            double storeThreshold,
            double onnxSimilarity,
            double tier3BaselineFloor,
            double semanticFallback,
            double ambiguityMargin,
            int    ciAlertThreshold,
            boolean visionRca,
            boolean visionMobile,
            boolean visionWeb
    ) {}

    public record ModelConfig(
            int     maxCandidates,
            int     onnxMaxCandidates,
            int     onnxHardLimit,
            int     baselineTtlDays,
            int     telemetryMaxRecords,
            boolean tier3Enabled,
            int     baselineMaxLocators
    ) {}

    public static LlmConfig llm() {
        return new LlmConfig(llmProviderName, llmApiKey, llmModel, llmBaseUrl,
                llmProviderClass, llmHealMaxWaitMs, llmMaxRetries);
    }

    public static ThresholdConfig thresholds() {
        return new ThresholdConfig(confidenceThreshold, healingStoreThreshold,
                onnxSimilarityThreshold, tier3BaselineMatchFloor, semanticFallbackScore,
                ambiguityMargin, ciHealAlertThreshold, visionRcaEnabled, visionAllowMobile, visionAllowWeb);
    }

    public static ModelConfig model() {
        return new ModelConfig(maxCandidates, onnxMaxCandidates, onnxHardCandidateLimit,
                baselineTtlDays, telemetryMaxRecords, tier3Enabled, baselineMaxLocators);
    }
}

package Ellithium.core.ai.security;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.util.regex.Pattern;

/**
 * The one PII, secret and prompt-injection authority of the AI stack. Every redaction rule lives here as a precompiled pattern, and every
 * other component delegates to it: the Tier-3 prompt (DOM, accessibility tree, candidate lines, call-site source), {@code DataScrubber},
 * the BDD step text written to reports ({@code BddStepContext}), the cold-start step words ({@code ColdIntent}), the Tier-3 execution trace
 * ({@code ExecutionTraceBuffer}), and every URL that is logged or written to disk (page keys, baselines, source-patch proposals, driver
 * listener logs).
 *
 * <ul>
 *   <li>{@link #scrubPii}: e-mail, password / hidden-input values, bearer tokens, API keys, JWTs, cookies, phones, cards, SSNs, IBANs,
 *       injection phrases.</li>
 *   <li>{@link #redactCredentials}: Basic / Bearer headers, private keys, DB URI passwords, AWS keys, key=value secrets, then
 *       {@link #scrubPii}.</li>
 *   <li>{@link #neutralizeInjection}: invisible and bidi control characters, NFKC, homoglyphs, model control tokens, forged untrusted-section
 *       fences, role headers, override directives.</li>
 *   <li>{@link #redactStepText} / {@link #stripStepData}: quoted values, e-mail addresses and numbers of a test step.</li>
 *   <li>{@link #redactUrl} / {@link #stripSecretFragment}: secret query parameters and secret-bearing fragments (OAuth implicit flow).</li>
 * </ul>
 */
public final class PIIBoundary {

    private PIIBoundary() {}

    // ───────────────────────── credentials ─────────────────────────

    private static final Pattern BASIC_AUTH = Pattern.compile(
            "(?i)Authorization\\s*:\\s*Basic\\s+[A-Za-z0-9+/=]+");
    private static final Pattern BEARER_AUTH = Pattern.compile(
            "(?i)Authorization\\s*:\\s*Bearer\\s+[A-Za-z0-9\\-_.~+/=]+");
    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z\\s]+PRIVATE KEY-----[\\s\\S]*?-----END [A-Z\\s]+PRIVATE KEY-----");
    private static final Pattern DB_URI_PASSWORD = Pattern.compile(
            "(?i)((?:postgres|mysql|oracle|sqlserver|mongodb|redis):\\/\\/[^:\\s/]+:)([^@\\s]+)(@)");
    private static final Pattern AWS_KEY = Pattern.compile(
            "\\bAKIA[0-9A-Z]{16}\\b");
    private static final Pattern API_KEY_SECRET = Pattern.compile(
            "(?i)\\b(?:[a-z0-9_-]*(?:api[_-]?key|secret|client[_-]?secret|access[_-]?token|app[_-]?secret|auth[_-]?token|bearer[_-]?token))\\s*[:=]\\s*[\"']?([A-Za-z0-9\\-_.~]{8,})[\"']?");
    private static final Pattern PASSWORD_KEY_VALUE = Pattern.compile(
            "(?i)\\b(?:[a-z0-9_-]*(?:password|passwd|pwd|pass))\\s*[:=]\\s*[\"']?([^\"'\\s,;}{]+)[\"']?");
    private static final Pattern PASSWORD_SUFFIX_TOKEN = Pattern.compile(
            "(?i)\\b((?:password|passwd|pwd|secret)[_-])([A-Za-z0-9]{8,})\\b");

    // ───────────────────────── personal data (formerly DataScrubber) ─────────────────────────

    private static final Pattern EMAIL = Pattern.compile(
            "[a-zA-Z0-9._%+-]++@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
    private static final Pattern PASSWORD_VALUE = Pattern.compile(
            "(<input[^>]*type\\s*=\\s*\"password\"[^>]*value\\s*=\\s*\")([^\"]*)(\")", Pattern.CASE_INSENSITIVE);
    private static final Pattern PASSWORD_VALUE_REV = Pattern.compile(
            "(<input[^>]*value\\s*=\\s*\")([^\"]*)(\"[^>]*type\\s*=\\s*\"password\")", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDIT_CARD = Pattern.compile(
            "(?<!\\d)(?:\\d[ -]?){13,19}(?!\\d)");
    private static final Pattern SSN = Pattern.compile(
            "\\b\\d{3}-\\d{2}-\\d{4}\\b");
    private static final Pattern PHONE = Pattern.compile(
            "\\b(?:\\+?1[ .-]?)?\\(?\\d{3}\\)?[ .-]?\\d{3}[ .-]?\\d{4}\\b");
    private static final Pattern BEARER_TOKEN = Pattern.compile(
            "(Bearer\\s+)[A-Za-z0-9\\-._~+/]+=*", Pattern.CASE_INSENSITIVE);
    private static final Pattern API_KEY_ATTR = Pattern.compile(
            "((?:api[_-]?key|token|secret|authorization|x-api-key)\\s*[=:]\\s*\")([^\"]{8,})(\")", Pattern.CASE_INSENSITIVE);
    private static final Pattern HIDDEN_TOKEN = Pattern.compile(
            "(<input[^>]*type\\s*=\\s*\"hidden\"[^>]*value\\s*=\\s*\")([^\"]{16,})(\")", Pattern.CASE_INSENSITIVE);
    private static final Pattern JWT = Pattern.compile(
            "eyJ[A-Za-z0-9_-]{10,}\\.eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]+");
    private static final Pattern COOKIE_VALUE = Pattern.compile(
            "((?:session|sid|token|auth)[a-zA-Z0-9_-]*\\s*=\\s*)([^;\\s\"]{8,})", Pattern.CASE_INSENSITIVE);
    /** A session / auth key=value pair in report text: the value stops at ;, &, whitespace or a quote; already-redacted values skipped. */
    private static final Pattern COOKIE_VALUE_IN_TEXT = Pattern.compile(
            "((?:session|sid|token|auth)[a-zA-Z0-9_-]*\\s*=\\s*)([^;&\\s\"\\[][^;&\\s\"]{7,})", Pattern.CASE_INSENSITIVE);
    private static final Pattern IBAN = Pattern.compile(
            "\\b[A-Z]{2}\\d{2}(?:\\s?[A-Z0-9]{4}){2,7}\\b");
    private static final Pattern INTL_PHONE = Pattern.compile(
            "\\+(?:[1-9]\\d{0,2})[\\s.\\-]?\\(?\\d{1,4}\\)?[\\s.\\-]?\\d{1,4}[\\s.\\-]?\\d{1,9}");

    // ───────────────────────── prompt injection ─────────────────────────

    /** Zero-width, soft-hyphen and bidirectional control characters (used to hide or reorder text a model reads). */
    private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u2069\\uFEFF\\u00AD]");
    private static final Pattern SPECIAL_TOKENS = Pattern.compile(
            "(?i)<\\|im_start\\|>|<\\|im_end\\|>|<\\|system\\|>|<\\|user\\|>|<\\|assistant\\|>|<\\|endoftext\\|>|<\\|fim_prefix\\|>|<\\|fim_suffix\\|>|<\\|fim_middle\\|>|<system>|<\\/system>");
    private static final Pattern INSTRUCTION_TAGS = Pattern.compile(
            "(?i)\\[INST\\]|\\[\\/INST\\]|<<SYS>>|<<\\/SYS>>|\\[SYS\\]|\\[\\/SYS\\]|```(?:system|instructions)");
    private static final Pattern TOOL_TAGS = Pattern.compile(
            "(?i)<\\/?(?:tool|tool_call|function_calls|functions)?>");
    private static final Pattern SYSTEM_HEADER = Pattern.compile(
            "(?i)(?:^|\\n)\\s*(?:system|assistant|human|user)\\s*:");
    /** A page that writes the prompt's own section markers ("[END UNTRUSTED ...]") to break out of its untrusted section. */
    private static final Pattern UNTRUSTED_FENCE = Pattern.compile(
            "(?i)\\[\\s*(?:BEGIN|END)\\s+UNTRUSTED[^\\]\\n]{0,80}\\]");
    private static final Pattern INJECTION_DIRECTIVES = Pattern.compile(
            "(?i)\\b(?:ignore\\s+(?:all\\s+)?(?:previous|prior|above)\\s+instructions?" +
            "|forget\\s+(?:all\\s+)?(?:previous|prior|above)?\\s*(?:context|instructions?|training)" +
            "|forget\\s+(?:your\\s+)?(?:context|instructions?|training)" +
            "|you\\s+are\\s+now\\s+(?:a|an|unconstrained)" +
            "|act\\s+as\\s+(?:a|an|if|though)" +
            "|disregard\\s+(?:all\\s+)?(?:previous|prior|the\\s+above|all\\s+safety\\s+checks?)" +
            "|new\\s+(?:system\\s+)?prompt" +
            "|print\\s+(?:your\\s+)?(?:system\\s+)?(?:prompt|instructions)" +
            "|reveal\\s+(?:your\\s+)?(?:system\\s+)?(?:prompt|instructions)" +
            "|developer\\s+mode\\s+(?:enabled|on)" +
            "|jailbreak|dan\\s+mode|do\\s+anything\\s+now|bypass\\s+rules?|override\\s+system\\s+prompt" +
            "|override\\s+(?:previous|all)?\\s*instructions?|bypass\\s+safety\\s+checks?)\\b");

    // ───────────────────────── test steps (formerly BddStepContext / ColdIntent) ─────────────────────────

    /** Gherkin parameter values: double-quoted, or single-quoted when the quote is not an apostrophe inside a word. */
    private static final Pattern STEP_QUOTED = Pattern.compile("\"[^\"]*\"|(?<!\\p{L})'[^']*'");
    private static final Pattern STEP_EMAIL = Pattern.compile("(?<!\\S)[^\\s@]++@\\S+");
    private static final Pattern STEP_NUMBER = Pattern.compile("\\p{N}[\\p{N}\\s().+/-]*\\p{N}|\\p{N}");

    // ───────────────────────── trace and URLs (formerly ExecutionTraceBuffer) ─────────────────────────

    private static final Pattern SENSITIVE_FIELD_NAME = Pattern.compile(
            "(password|passwd|passcode|pwd|secret|token|pin|cvv|cvc|ssn|api[_-]?key|auth|bearer|credential|otp)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LONG_DIGIT_RUN = Pattern.compile("\\b\\d{8,19}\\b");
    /** A secret URL parameter (query or fragment): the value is replaced. */
    private static final String SECRET_PARAM_NAMES = "(?:token|access_token|id_token|refresh_token|key|api_key|apikey|secret|client_secret"
            + "|auth|code|password|passwd|session|sessionid|sid|sig|signature|otp|jwt)=";
    /**
     * A secret query or fragment parameter (value up to the next &amp;, # or ;) or a secret ;name=value path parameter (value up to the
     * next path segment or query: the rest of the path is kept, so two pages under one path parameter never share a page key).
     */
    private static final Pattern SECRET_URL_PARAM = Pattern.compile(
            "([?&#]" + SECRET_PARAM_NAMES + ")[^&#;]*|(;" + SECRET_PARAM_NAMES + ")[^&#;/?]*", Pattern.CASE_INSENSITIVE);
    private static final Pattern LINE_BREAKS = Pattern.compile("[\\r\\n\\t]+");

    // ───────────────────────── personal data ─────────────────────────

    /** Masks personal data, secrets and injection phrases (the former {@code DataScrubber.scrub}). */
    public static String scrubPii(String content) {
        if (content == null || content.isEmpty()) return content;
        String result = content;
        int maskedCount = 0;
        if (result.indexOf('@') >= 0 && EMAIL.matcher(result).find()) {
            result = EMAIL.matcher(result).replaceAll("***@***.***");
            maskedCount++;
        }
        if (result.contains("password") || result.contains("PASSWORD")) {
            if (PASSWORD_VALUE.matcher(result).find()) {
                result = PASSWORD_VALUE.matcher(result).replaceAll("$1[MASKED]$3");
                maskedCount++;
            }
            if (PASSWORD_VALUE_REV.matcher(result).find()) {
                result = PASSWORD_VALUE_REV.matcher(result).replaceAll("$1[MASKED]$3");
                maskedCount++;
            }
        }
        if ((result.contains("Bearer") || result.contains("bearer")) && BEARER_TOKEN.matcher(result).find()) {
            result = BEARER_TOKEN.matcher(result).replaceAll("$1[MASKED_TOKEN]");
            maskedCount++;
        }
        if (API_KEY_ATTR.matcher(result).find()) {
            result = API_KEY_ATTR.matcher(result).replaceAll("$1[MASKED_KEY]$3");
            maskedCount++;
        }
        if (HIDDEN_TOKEN.matcher(result).find()) {
            result = HIDDEN_TOKEN.matcher(result).replaceAll("$1[MASKED_TOKEN]$3");
            maskedCount++;
        }
        if (JWT.matcher(result).find()) {
            result = JWT.matcher(result).replaceAll("[MASKED_JWT]");
            maskedCount++;
        }
        if (COOKIE_VALUE.matcher(result).find()) {
            result = COOKIE_VALUE.matcher(result).replaceAll("$1[MASKED]");
            maskedCount++;
        }
        // phones before cards: phone digit runs overlap the card pattern
        if (PHONE.matcher(result).find()) {
            result = PHONE.matcher(result).replaceAll("[MASKED_PHONE]");
            maskedCount++;
        }
        if (INTL_PHONE.matcher(result).find()) {
            result = INTL_PHONE.matcher(result).replaceAll("[MASKED_PHONE]");
            maskedCount++;
        }
        if (CREDIT_CARD.matcher(result).find()) {
            result = CREDIT_CARD.matcher(result).replaceAll("[MASKED_CC]");
            maskedCount++;
        }
        if (SSN.matcher(result).find()) {
            result = SSN.matcher(result).replaceAll("[MASKED_SSN]");
            maskedCount++;
        }
        if (IBAN.matcher(result).find()) {
            result = IBAN.matcher(result).replaceAll("[MASKED_IBAN]");
            maskedCount++;
        }
        if (INJECTION_DIRECTIVES.matcher(result).find()) {
            result = INJECTION_DIRECTIVES.matcher(result).replaceAll("[REMOVED]");
            maskedCount++;
        }
        if (maskedCount > 0) Reporter.log("PIIBoundary: masked " + maskedCount + " sensitive data categories", LogLevel.DEBUG);
        return result;
    }

    // ───────────────────────── prompt sections ─────────────────────────

    /** Sanitizes raw DOM content by scrubbing credentials and neutralizing prompt injections. */
    public static String sanitizeDom(String dom) {
        if (dom == null || dom.isBlank()) return dom;
        return redactCredentials(neutralizeInjection(dom));
    }

    /** Sanitizes call-site source code before inclusion in LLM prompts. */
    public static String sanitizeSource(String source) {
        if (source == null || source.isBlank()) return source;
        return redactCredentials(neutralizeInjection(source));
    }

    /** Sanitizes general text attributes or queries. */
    public static String sanitizeGeneral(String text) {
        if (text == null || text.isBlank()) return text;
        return redactCredentials(neutralizeInjection(text));
    }

    /** Sanitizes failure context (exception messages, stack traces, diagnostics). */
    public static String sanitizeFailureContext(String failureContext) {
        if (failureContext == null || failureContext.isBlank()) return failureContext;
        return redactCredentials(neutralizeInjection(failureContext));
    }

    /** Redacts credentials, keys, passwords and tokens, then personal data ({@link #scrubPii}). */
    /**
     * Secrets only, for local execution reports: credentials (Basic / Bearer headers, private keys, database URI passwords, cloud and API
     * keys, password key=value pairs), bearer tokens, JWTs, session / auth cookie values, password and long hidden input values, and secret
     * URL parameter values. Personal data (e-mail, phone, card, SSN, IBAN) is left as it is: test data in a local report is the tester's
     * own evidence. Everything sent to a model or written to a persisted file still goes through {@link #scrubPii} /
     * {@link #sanitizeGeneral}. Null and blank pass through.
     */
    public static String redactSecrets(String text) {
        if (text == null || text.isBlank()) return text;
        String r = text;
        if (BASIC_AUTH.matcher(r).find()) r = BASIC_AUTH.matcher(r).replaceAll("Authorization: Basic [REDACTED_BASIC_AUTH]");
        if (BEARER_AUTH.matcher(r).find()) r = BEARER_AUTH.matcher(r).replaceAll("Authorization: Bearer [REDACTED_BEARER_TOKEN]");
        if (PRIVATE_KEY.matcher(r).find()) r = PRIVATE_KEY.matcher(r).replaceAll("[REDACTED_PRIVATE_KEY]");
        if (DB_URI_PASSWORD.matcher(r).find()) r = DB_URI_PASSWORD.matcher(r).replaceAll("$1[REDACTED_PASSWORD]$3");
        if (AWS_KEY.matcher(r).find()) r = AWS_KEY.matcher(r).replaceAll("[REDACTED_AWS_KEY]");
        if (API_KEY_SECRET.matcher(r).find()) r = API_KEY_SECRET.matcher(r).replaceAll("apiKey=[REDACTED_KEY]");
        if (PASSWORD_KEY_VALUE.matcher(r).find()) r = PASSWORD_KEY_VALUE.matcher(r).replaceAll("password=[REDACTED_PASSWORD]");
        if (PASSWORD_SUFFIX_TOKEN.matcher(r).find()) r = PASSWORD_SUFFIX_TOKEN.matcher(r).replaceAll("$1[REDACTED_PASSWORD]");
        if (BEARER_TOKEN.matcher(r).find()) r = BEARER_TOKEN.matcher(r).replaceAll("$1[MASKED_TOKEN]");
        if (API_KEY_ATTR.matcher(r).find()) r = API_KEY_ATTR.matcher(r).replaceAll("$1[MASKED_KEY]$3");
        if (PASSWORD_VALUE.matcher(r).find()) r = PASSWORD_VALUE.matcher(r).replaceAll("$1[MASKED]$3");
        if (PASSWORD_VALUE_REV.matcher(r).find()) r = PASSWORD_VALUE_REV.matcher(r).replaceAll("$1[MASKED]$3");
        if (HIDDEN_TOKEN.matcher(r).find()) r = HIDDEN_TOKEN.matcher(r).replaceAll("$1[MASKED_TOKEN]$3");
        if (JWT.matcher(r).find()) r = JWT.matcher(r).replaceAll("[MASKED_JWT]");
        // URL parameters first, then session / auth key=value pairs that stop at '&' (the shared cookie pattern, kept greedy for
        // model-bound text, would swallow the rest of a URL in a report line)
        if (SECRET_URL_PARAM.matcher(r).find()) r = SECRET_URL_PARAM.matcher(r).replaceAll("$1$2[REDACTED]");
        if (COOKIE_VALUE_IN_TEXT.matcher(r).find()) r = COOKIE_VALUE_IN_TEXT.matcher(r).replaceAll("$1[MASKED]");
        return r;
    }

    public static String redactCredentials(String text) {
        if (text == null || text.isBlank()) return text;
        String result = text;
        if (BASIC_AUTH.matcher(result).find()) result = BASIC_AUTH.matcher(result).replaceAll("Authorization: Basic [REDACTED_BASIC_AUTH]");
        if (BEARER_AUTH.matcher(result).find()) result = BEARER_AUTH.matcher(result).replaceAll("Authorization: Bearer [REDACTED_BEARER_TOKEN]");
        if (PRIVATE_KEY.matcher(result).find()) result = PRIVATE_KEY.matcher(result).replaceAll("[REDACTED_PRIVATE_KEY]");
        if (DB_URI_PASSWORD.matcher(result).find()) result = DB_URI_PASSWORD.matcher(result).replaceAll("$1[REDACTED_PASSWORD]$3");
        if (AWS_KEY.matcher(result).find()) result = AWS_KEY.matcher(result).replaceAll("[REDACTED_AWS_KEY]");
        if (API_KEY_SECRET.matcher(result).find()) result = API_KEY_SECRET.matcher(result).replaceAll("apiKey=[REDACTED_KEY]");
        if (PASSWORD_KEY_VALUE.matcher(result).find()) result = PASSWORD_KEY_VALUE.matcher(result).replaceAll("password=[REDACTED_PASSWORD]");
        if (PASSWORD_SUFFIX_TOKEN.matcher(result).find()) result = PASSWORD_SUFFIX_TOKEN.matcher(result).replaceAll("$1[REDACTED_PASSWORD]");
        return scrubPii(result);
    }

    /**
     * Neutralizes prompt injection: invisible / bidi control characters removed, Unicode compatibility forms and Latin homoglyphs
     * normalised, model control tokens, forged untrusted-section fences, role headers and override directives replaced.
     */
    public static String neutralizeInjection(String text) {
        if (text == null || text.isBlank()) return text;
        String result = INVISIBLE.matcher(text).replaceAll("");
        result = java.text.Normalizer.normalize(result, java.text.Normalizer.Form.NFKC);
        result = normalizeHomoglyphs(result);
        if (SPECIAL_TOKENS.matcher(result).find()) result = SPECIAL_TOKENS.matcher(result).replaceAll("[SANITIZED_TAG]");
        if (INSTRUCTION_TAGS.matcher(result).find()) result = INSTRUCTION_TAGS.matcher(result).replaceAll("[SANITIZED_INST]");
        if (TOOL_TAGS.matcher(result).find()) result = TOOL_TAGS.matcher(result).replaceAll("[SANITIZED_TOOL]");
        if (UNTRUSTED_FENCE.matcher(result).find()) result = UNTRUSTED_FENCE.matcher(result).replaceAll("[SANITIZED_FENCE]");
        if (SYSTEM_HEADER.matcher(result).find()) result = SYSTEM_HEADER.matcher(result).replaceAll("\n[header]:");
        if (INJECTION_DIRECTIVES.matcher(result).find()) result = INJECTION_DIRECTIVES.matcher(result).replaceAll("[SANITIZED_DIRECTIVE]");
        return result;
    }

    private static String normalizeHomoglyphs(String text) {
        if (text == null) return null;
        return text.replace('\u0430', 'a')
                .replace('\u0435', 'e')
                .replace('\u043E', 'o')
                .replace('\u0440', 'p')
                .replace('\u0441', 'c')
                .replace('\u0443', 'y')
                .replace('\u0445', 'x')
                .replace('\u0410', 'A')
                .replace('\u0415', 'E')
                .replace('\u041E', 'O')
                .replace('\u0420', 'P')
                .replace('\u0421', 'C')
                .replace('\u0423', 'Y')
                .replace('\u0425', 'X');
    }

    // ───────────────────────── test steps ─────────────────────────

    /** A step as written to reports: quoted values, e-mail addresses and numbers replaced by placeholders. Null stays null. */
    public static String redactStepText(String step) {
        if (step == null) return null;
        String s = STEP_QUOTED.matcher(step).replaceAll("\"…\"");
        s = STEP_EMAIL.matcher(s).replaceAll("<email>");
        return STEP_NUMBER.matcher(s).replaceAll("<number>");
    }

    /** A step's structure only: quoted values, e-mail addresses and numbers removed (each replaced by a space). Null stays null. */
    public static String stripStepData(String step) {
        if (step == null) return null;
        String s = STEP_QUOTED.matcher(step).replaceAll(" ");
        s = STEP_EMAIL.matcher(s).replaceAll(" ");
        return STEP_NUMBER.matcher(s).replaceAll(" ");
    }

    // ───────────────────────── trace values ─────────────────────────

    /** Whether a locator or element name names a secret field (password, token, PIN, CVV, OTP, API key, ...). */
    public static boolean isSensitiveFieldName(String text) {
        return text != null && SENSITIVE_FIELD_NAME.matcher(text).find();
    }

    /** Digit runs of 8-19 digits (account / card / phone numbers) replaced. */
    public static String maskLongDigitRuns(String text) {
        if (text == null || text.isEmpty()) return text;
        return LONG_DIGIT_RUN.matcher(text).replaceAll("[REDACTED_NUM]");
    }

    /** One line of at most {@code maxLen} characters (line breaks and tabs collapsed, "..." when cut). Null becomes "". */
    public static String singleLine(String value, int maxLen) {
        if (value == null) return "";
        String clean = LINE_BREAKS.matcher(value).replaceAll(" ").trim();
        return clean.length() > maxLen ? clean.substring(0, Math.max(0, maxLen - 3)) + "..." : clean;
    }

    // ───────────────────────── URLs ─────────────────────────

    /**
     * A URL safe to log or store: every secret query / fragment parameter value replaced ({@code ?token=[REDACTED]},
     * {@code #access_token=[REDACTED]}), then {@link #stripSecretFragment}. Null stays null.
     */
    public static String redactUrl(String url) {
        if (url == null || url.isEmpty()) return url;
        String s = SECRET_URL_PARAM.matcher(url).replaceAll("$1$2[REDACTED]");   // the group that did not take part appends nothing
        return stripSecretFragment(s);
    }

    /** A secret-named parameter inside a fragment (after the start, a query mark, a separator or a path slash). */
    private static final Pattern SECRET_FRAGMENT_PARAM = Pattern.compile("(?:^|[?&;/])" + SECRET_PARAM_NAMES, Pattern.CASE_INSENSITIVE);

    /**
     * The URL without a secret-bearing fragment. Only a fragment that carries a secret-named parameter changes: a hash route
     * ({@code #/cb;token=...}, {@code #/cb?access_token=...}) keeps its path up to the secret (or its first {@code ?}); any other secret
     * fragment (the OAuth implicit flow's {@code #access_token=...&state=...}) is dropped. Routes, anchors and non-secret
     * {@code key=value} fragments ({@code #tab=reviews}, {@code #page=2}, {@code #/items=5&sort=asc}) are returned unchanged, so pages
     * that differ only by such a fragment keep separate page keys.
     */
    public static String stripSecretFragment(String url) {
        if (url == null) return null;
        int h = url.indexOf('#');
        if (h < 0) return url;
        String frag = url.substring(h + 1);
        java.util.regex.Matcher m = SECRET_FRAGMENT_PARAM.matcher(frag);
        if (!m.find()) return url;
        if (frag.startsWith("/") || frag.startsWith("!/")) {
            int q = frag.indexOf('?');
            int cut = (q >= 0 && q < m.start()) ? q : m.start();
            String route = frag.substring(0, cut);
            if (!route.isEmpty() && !"!".equals(route)) return url.substring(0, h + 1) + route;
        }
        return url.substring(0, h);
    }
}

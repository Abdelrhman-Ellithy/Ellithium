package Ellithium.core.reporting.internal;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hides passwords, tokens and keys in the traffic of an API call before it reaches the report. Other values stay visible, because
 * nobody can understand a failed call without them.
 */
public final class SecretMask {

    public static final String MASK = "********";

    private static final Set<String> SECRET_WORDS = Set.of("password", "passwd", "pwd", "passcode", "passphrase", "secret", "token",
            "jwt", "credential", "authorization", "cookie", "csrf", "xsrf", "otp", "pin", "cvv", "cvc", "ccv", "ssn");
    /** Too short or too common to count inside a longer name such as {@code passCount} or {@code authType}. */
    private static final Set<String> SECRET_ALONE = Set.of("pass", "auth", "bearer", "session", "sid", "sig", "signature", "pan");
    private static final Set<String> SECRET_PAIRS = Set.of("api key", "access key", "secret key", "private key", "signing key",
            "encryption key", "subscription key", "account key", "master key", "auth key", "session id", "session key", "auth code",
            "authorization code", "security code", "card number");
    /** {@code tokenType} and {@code passwordExpiresAt} talk about a secret and do not hold one. */
    private static final Set<String> ABOUT_A_SECRET = Set.of("type", "required", "policy", "length", "count", "valid", "enabled",
            "strength", "hint", "name", "at", "in", "expiry", "expires", "expiration", "expired", "url", "uri", "endpoint");
    private static final List<String> GLUED = List.of("password", "passwd", "secret", "token", "cookie", "credential", "apikey",
            "accesskey", "privatekey", "sessionid");

    /**
     * The start of {@code name=value}, {@code name: value} and {@code "name": "value"}, in forms, addresses, XML attributes and broken
     * JSON. Every pattern here starts only at the beginning of a word, so a long text is read once and not once for each letter.
     */
    private static final Pattern NAME = Pattern.compile("(?<![\\w.-])([\\w.-]{2,64}+)\\\\{0,3}[\"']?\\s{0,3}[=:]\\s{0,3}");
    private static final Pattern VALUE = Pattern.compile(
            "\"(?:[^\"\\\\]|\\\\.)*+\"|'[^']*+'|\\\\{1,3}\"[^\"]*+\"|[^\\s&,;\"'<>{}\\[\\]]++");
    private static final Pattern ELEMENT = Pattern.compile("<([\\w:.-]{2,64}+)((?:\\s[^<>]*+)?)>([^<]++)</");
    private static final Pattern TOKEN = Pattern.compile(
            "(?<![\\w-])eyJ[\\w-]{8,}+\\.[\\w-]{4,}(?:\\.[\\w-]*)?|(?i:\\b(Bearer|Basic|Digest)\\s+)[\\w+/=.~-]{8,}");
    /** Without one of these no token is in a text, and looking for them is much cheaper than a pattern. */
    private static final List<String> MARKS = List.of("eyJ", "earer ", "asic ", "igest ", "EARER ", "ASIC ", "IGEST ");
    private static final int DEEPEST = 10_000;
    /** Below this no line is indented, because the spaces alone would grow with the square of the depth. */
    private static final int INDENTED = 32;
    private static final int JSON_IN_JSON = 3;

    private SecretMask() {}

    /** True when a field, header or parameter with this name holds a secret. */
    public static boolean isSecretName(String name) {
        List<String> words = name == null ? List.of() : words(name);
        return switch (words.size()) {
            case 0 -> false;
            case 1 -> SECRET_ALONE.contains(words.getFirst()) || holdsASecretWord(words);
            default -> !ABOUT_A_SECRET.contains(words.getLast()) && holdsASecretWord(words);
        };
    }

    private static boolean holdsASecretWord(List<String> words) {
        String before = "";
        for (String word : words) {
            if (word.startsWith("expir")) return false;
            if (isSecretWord(word) || SECRET_PAIRS.contains(before + " " + word)) return true;
            before = word;
        }
        return false;
    }

    private static boolean isSecretWord(String word) {
        return SECRET_WORDS.contains(word) || GLUED.stream().anyMatch(word::endsWith);
    }

    /** {@code accessToken}, {@code ACCESS_TOKEN} and {@code X-Access-Tokens} all hold the words access and token. */
    static List<String> words(String name) {
        List<String> words = new ArrayList<>(4);
        int start = 0;
        for (int i = 0; i <= name.length(); i++) {
            boolean end = i == name.length();
            boolean separator = !end && !Character.isLetter(name.charAt(i));
            boolean capital = !end && i > start && Character.isUpperCase(name.charAt(i))
                    && (Character.isLowerCase(name.charAt(i - 1)) || i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1)));
            if (!end && !separator && !capital) continue;
            if (i > start) {
                String word = name.substring(start, i).toLowerCase(java.util.Locale.ROOT);
                words.add(word.length() > 3 && word.endsWith("s") && !word.endsWith("ss") ? word.substring(0, word.length() - 1) : word);
            }
            start = separator ? i + 1 : i;
        }
        return words;
    }

    public static String value(String name, String value) {
        return value == null ? null : isSecretName(name) ? MASK : text(value);
    }

    /** A body in any format. Valid JSON comes back with one field on each line. */
    public static String body(String body) {
        return body(body, 0);
    }

    private static String body(String body, int depth) {
        if (body == null || body.isBlank()) return body;
        char first = body.charAt(firstVisible(body));
        if (first == '{' || first == '[') {
            try {
                return json(body, depth);
            } catch (IOException | IllegalStateException notJson) {
                // The text rules below also know the pairs of a broken document.
            }
        }
        return text(body);
    }

    /** Copies the document piece by piece, so a large answer never stands in memory as a tree. */
    private static String json(String body, int depth) throws IOException {
        StringWriter result = new StringWriter(body.length() + body.length() / 4);
        Map<String, Boolean> known = new HashMap<>();
        try (JsonReader in = new JsonReader(new StringReader(body)); JsonWriter out = new JsonWriter(result)) {
            in.setNestingLimit(DEEPEST);
            out.setIndent("  ");
            out.setHtmlSafe(false);
            boolean secret = false;
            int level = 0;
            for (JsonToken token = in.peek(); token != JsonToken.END_DOCUMENT; token = in.peek()) {
                if (secret && token != JsonToken.BOOLEAN && token != JsonToken.NULL) {
                    in.skipValue();
                    out.value(MASK);
                    secret = false;
                    continue;
                }
                int next = level + step(token);
                if (next > INDENTED != level > INDENTED) out.setIndent(next > INDENTED ? "" : "  ");
                level = next;
                secret = token == JsonToken.NAME && known.computeIfAbsent(copyName(in, out), SecretMask::isSecretName);
                if (token != JsonToken.NAME) copy(token, in, out, depth);
            }
        }
        return result.toString();
    }

    /** How many levels deeper the document goes with this token. */
    private static int step(JsonToken token) {
        return switch (token) {
            case BEGIN_OBJECT, BEGIN_ARRAY -> 1;
            case END_OBJECT, END_ARRAY -> -1;
            default -> 0;
        };
    }

    private static String copyName(JsonReader in, JsonWriter out) throws IOException {
        String name = in.nextName();
        out.name(name);
        return name;
    }

    private static void copy(JsonToken token, JsonReader in, JsonWriter out, int depth) throws IOException {
        switch (token) {
            case BEGIN_OBJECT -> { in.beginObject(); out.beginObject(); }
            case END_OBJECT -> { in.endObject(); out.endObject(); }
            case BEGIN_ARRAY -> { in.beginArray(); out.beginArray(); }
            case END_ARRAY -> { in.endArray(); out.endArray(); }
            case STRING -> out.value(inside(in.nextString(), depth));
            case NUMBER -> out.jsonValue(in.nextString());
            case BOOLEAN -> out.value(in.nextBoolean());
            default -> { in.nextNull(); out.nullValue(); }
        }
    }

    /** A text inside a document can be a document or an address itself. */
    private static String inside(String value, int depth) {
        if (depth < JSON_IN_JSON && value.length() > 2 && (value.charAt(0) == '{' || value.charAt(0) == '[')) {
            return body(value, depth + 1);
        }
        return text(value);
    }

    /** Text without a known format: an address, a form, XML, a log line. */
    public static String text(String text) {
        if (text == null || text.length() < 4) return text;
        String result = text;
        if (result.indexOf('<') >= 0) {
            result = ELEMENT.matcher(result).replaceAll(found -> Matcher.quoteReplacement(
                    isSecretName(localName(found.group(1))) ? "<" + found.group(1) + found.group(2) + ">" + MASK + "</" : found.group()));
        }
        if (mayHoldAToken(result)) {
            result = TOKEN.matcher(result).replaceAll(found -> Matcher.quoteReplacement(
                    found.group(1) == null ? MASK : found.group(1) + " " + MASK));
        }
        return result.indexOf('=') >= 0 || result.indexOf(':') >= 0 ? pairs(result) : result;
    }

    private static boolean mayHoldAToken(String text) {
        for (String mark : MARKS) {
            if (text.contains(mark)) return true;
        }
        return false;
    }

    /** A value is skipped only when it is hidden. {@code host:80/?token=x} is no value of the name host, it holds another pair. */
    private static String pairs(String text) {
        Matcher name = NAME.matcher(text);
        StringBuilder result = null;
        int copied = 0;
        for (int from = 0; name.find(from); ) {
            from = name.end();
            if (!isSecretName(name.group(1))) continue;
            Matcher value = VALUE.matcher(text).region(from, text.length());
            if (!value.lookingAt()) continue;
            if (result == null) result = new StringBuilder(text.length());
            String quote = text.substring(from, from + quotes(text, from));
            result.append(text, copied, from).append(quote).append(MASK).append(quote);
            copied = from = value.end();
        }
        return result == null ? text : result.append(text, copied, text.length()).toString();
    }

    /** The length of the quote at this place, with the backslashes of a document inside another one. */
    private static int quotes(String text, int at) {
        int end = at;
        while (end < text.length() && text.charAt(end) == '\\') end++;
        return end < text.length() && (text.charAt(end) == '"' || text.charAt(end) == '\'') ? end - at + 1 : 0;
    }

    private static String localName(String name) {
        return name.substring(name.indexOf(':') + 1);
    }

    private static int firstVisible(String text) {
        int at = 0;
        while (Character.isWhitespace(text.charAt(at)) || text.charAt(at) == '\uFEFF') at++;
        return at;
    }
}

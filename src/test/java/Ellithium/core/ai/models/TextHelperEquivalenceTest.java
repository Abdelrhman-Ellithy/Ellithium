package Ellithium.core.ai.models;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;

/**
 * The regex-free normalizeText / meaningfulAlphaTokens must return exactly what the original regex implementations
 * returned. Randomised over adversarial alphabets (all \s characters, other control characters, separators, Unicode
 * spaces, mixed case, digits) plus hand-picked edge cases.
 */
public class TextHelperEquivalenceTest {
    private static final Pattern WS = Pattern.compile("\\s+");
    private static final Pattern TOKEN_SPLIT =
            Pattern.compile("(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[-_\\s]+");

    private static String refNormalize(String s) {
        if (s == null) return null;
        String collapsed = WS.matcher(s.trim()).replaceAll(" ");
        return collapsed.isBlank() ? null : collapsed;
    }

    private static List<String> refTokens(String lower) {
        List<String> out = new ArrayList<>();
        for (String t : TOKEN_SPLIT.split(lower)) {
            String w = t.trim();
            if (w.length() >= 3) out.add(w);
        }
        return out;
    }

    private static final Pattern CAMEL = Pattern.compile("([a-z0-9])([A-Z])");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-zA-Z0-9]+");
    private static final Pattern NON_ALNUM_LOWER = Pattern.compile("[^a-z0-9]+");

    private static java.util.Set<String> refTokenizeWords(String s) {
        if (s == null || s.isBlank()) return java.util.Collections.emptySet();
        java.util.Set<String> set = new java.util.HashSet<>();
        for (String p : NON_ALNUM.split(CAMEL.matcher(s).replaceAll("$1 $2").toLowerCase(java.util.Locale.ROOT))) {
            if (!p.isBlank()) set.add(p);
        }
        return set;
    }

    private static java.util.Set<String> refRawWords(String s) {
        java.util.Set<String> set = new java.util.HashSet<>();
        if (s == null || s.isBlank()) return set;
        for (String part : NON_ALNUM_LOWER.split(s.toLowerCase(java.util.Locale.ROOT))) if (part.length() >= 2) set.add(part);
        return set;
    }

    private static final char[] TOKEN_ALPHABET = {' ', '-', '_', '.', '/', '\t', 'a', 'b', 'c', 'x', 'z', 'A', 'B', 'C', 'Z',
            '0', '1', '9', 'K', 'İ', 'é', 'É', 'ß', 's', 'S'};

    private static String randomToken(Random r) {
        int len = r.nextInt(20);
        StringBuilder b = new StringBuilder(len);
        for (int i = 0; i < len; i++) b.append(TOKEN_ALPHABET[r.nextInt(TOKEN_ALPHABET.length)]);
        return b.toString();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void tokenizersIdenticalToRegexImplementations() throws Exception {
        Method raw = ElementFingerprint.class.getDeclaredMethod("extractRawWords", String.class);
        Method meaningful = ElementFingerprint.class.getDeclaredMethod("extractMeaningfulWords", String.class, boolean.class);
        raw.setAccessible(true);
        meaningful.setAccessible(true);
        Pattern stopRef = NON_ALNUM_LOWER;
        java.lang.reflect.Field stopField = ElementFingerprint.class.getDeclaredField("STOP_WORDS");
        stopField.setAccessible(true);
        java.util.Set<String> stop = (java.util.Set<String>) stopField.get(null);
        List<String> cases = new ArrayList<>(List.of("", " ", "loginButton", "XMLHttpRequest", "a1B2C", "save_and-continue",
                "Sign In", "Kelvin", "İstanbul", "buttons", "class", "x1Y", "ABCdef", "the cart items"));
        Random r = new Random(77L);
        for (int i = 0; i < 200_000; i++) cases.add(randomToken(r));
        for (String s : cases) {
            Assert.assertEquals(ElementFingerprint.tokenizeWords(s), refTokenizeWords(s), "tokenizeWords(" + escape(s) + ")");
            Assert.assertEquals(raw.invoke(null, s), refRawWords(s), "extractRawWords(" + escape(s) + ")");
            for (boolean stem : new boolean[]{false, true}) {
                java.util.Set<String> ref = new java.util.HashSet<>();
                if (!s.isBlank()) {
                    for (String part : stopRef.split(s)) {
                        if (part.length() < 2 || stop.contains(part)) continue;
                        if (stem && part.length() >= 5 && part.endsWith("s") && !part.endsWith("ss")) part = part.substring(0, part.length() - 1);
                        ref.add(part);
                    }
                }
                Assert.assertEquals(meaningful.invoke(null, s, stem), ref, "extractMeaningfulWords(" + escape(s) + ", " + stem + ")");
            }
        }
    }

    private static final char[] ALPHABET = {
            ' ', ' ', ' ', '\t', '\n', '\u000B', '\f', '\r', '\u0001', '\u001F', ' ', ' ', '　',
            '-', '_', '-', '_', '.', '/', 'a', 'b', 'c', 'x', 'y', 'z', 'A', 'B', 'Z', '0', '7', 'é', 'İ'};

    private static String random(Random r) {
        int len = r.nextInt(24);
        StringBuilder b = new StringBuilder(len);
        for (int i = 0; i < len; i++) b.append(ALPHABET[r.nextInt(ALPHABET.length)]);
        return b.toString();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void identicalToRegexImplementations() throws Exception {
        Method norm = ElementFingerprint.class.getDeclaredMethod("normalizeText", String.class);
        Method toks = ElementFingerprint.class.getDeclaredMethod("meaningfulAlphaTokens", String.class);
        norm.setAccessible(true);
        toks.setAccessible(true);
        List<String> cases = new ArrayList<>(List.of("", " ", "  a  b  ", "\t\n", "a\u000Bb", "Sign in", "a \t b",
                " x ", "save-and_continue", "--__  ", "abc", "ab c", "\u0001abc\u0001", "a  ", "  a", "a\r\n\tb"));
        Random r = new Random(20261206L);
        for (int i = 0; i < 200_000; i++) cases.add(random(r));
        int checked = 0;
        for (String s : cases) {
            Assert.assertEquals(norm.invoke(null, s), refNormalize(s), "normalizeText(" + escape(s) + ")");
            String lower = s.toLowerCase(java.util.Locale.ROOT);
            Assert.assertEquals((List<String>) toks.invoke(null, lower), refTokens(lower), "meaningfulAlphaTokens(" + escape(lower) + ")");
            checked++;
        }
        Assert.assertNull(norm.invoke(null, (String) null));
        Assert.assertEquals(checked, cases.size());
    }

    private static String escape(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) b.append(c < 0x20 || c > 0x7E ? String.format("\\u%04X", (int) c) : String.valueOf(c));
        return b.toString();
    }
}

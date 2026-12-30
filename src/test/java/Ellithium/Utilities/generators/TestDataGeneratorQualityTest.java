package Ellithium.Utilities.generators;

import Ellithium.Utilities.generators.TestDataGenerator.CardType;
import Ellithium.Utilities.generators.TestDataGenerator.Person;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static org.testng.Assert.*;

/** Checks that the generated values are well-formed, safe and repeatable, not only that they are not empty. */
public class TestDataGeneratorQualityTest {

    private static final int N = 200;

    private static void each(Supplier<String> value, String regex) {
        for (int i = 0; i < N; i++) {
            String v = value.get();
            assertTrue(v.matches(regex), "'" + v + "' does not match " + regex);
        }
    }

    /** The Luhn check of card numbers, written independently of the generator. */
    private static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--, twice = !twice) {
            int d = Character.digit(digits.charAt(i), 10) * (twice ? 2 : 1);
            sum += d / 10 + d % 10;
        }
        return sum % 10 == 0;
    }

    @Test
    public void contactDataCannotReachARealPerson() {
        each(TestDataGenerator::getRandomEmail, "[a-z]+\\.[a-z]+\\d+@example\\.(com|net|org)");
        each(TestDataGenerator::getUniqueEmail, "user[a-z0-9]+@example\\.com");
        each(TestDataGenerator::getRandomPhoneNumber, "\\(\\d{3}\\) 555-01\\d{2}");
        each(TestDataGenerator::getRandomWebsite, "www\\.[a-z]+-[a-z]+\\.example\\.(com|net|org)");
        each(TestDataGenerator::getRandomUrl, "https://www\\.[a-z-]+\\.example\\.(com|net|org)/[a-z]+/\\d+");
        each(TestDataGenerator::getRandomMacAddress, "02(:[0-9a-f]{2}){5}");
        each(TestDataGenerator::getRandomIPv6Address, "2001:db8(:[0-9a-f]{1,4}){6}");
        for (int i = 0; i < N; i++) {
            String[] p = TestDataGenerator.getRandomIPAddress().split("\\.");
            assertEquals(p.length, 4);
            assertEquals(p[0], "10");
            for (String x : p) assertTrue(Integer.parseInt(x) <= 255);
        }
        assertTrue(TestDataGenerator.getRandomEmail("mail.test").endsWith("@mail.test"));
    }

    @Test
    public void cardNumbersHaveAValidCheckDigitAndBrand() {
        Map<CardType, String> layout = Map.of(CardType.VISA, "4\\d{15}", CardType.MASTERCARD, "51\\d{14}", CardType.AMEX, "37\\d{13}", CardType.DISCOVER, "6011\\d{12}");
        for (CardType t : CardType.values()) {
            for (int i = 0; i < N; i++) {
                String n = TestDataGenerator.getRandomCreditCardNumber(t);
                assertTrue(n.matches(layout.get(t)), t + " " + n);
                assertTrue(luhn(n), n);
                assertFalse(luhn(n.substring(0, n.length() - 1) + (Character.digit(n.charAt(n.length() - 1), 10) + 1) % 10), "a wrong check digit must fail");
            }
            assertEquals(TestDataGenerator.getRandomCreditCardCvv(t).length(), t == CardType.AMEX ? 4 : 3);
        }
        for (int i = 0; i < N; i++) {
            String n = TestDataGenerator.getRandomCreditCardNumber();
            assertTrue(n.matches("\\d{4}-\\d{4}-\\d{4}-\\d{4}"), n);
            assertTrue(luhn(n.replace("-", "")), n);
            LocalDate expiry = LocalDate.parse(TestDataGenerator.getRandomCreditCardExpiry());
            assertTrue(expiry.isAfter(LocalDate.now()) && expiry.isBefore(LocalDate.now().plusYears(5).plusMonths(2)), "expiry " + expiry);
        }
    }

    @Test
    public void bankAccountNumbersHaveValidCheckDigitsAndLengths() {
        // the lengths of the IBAN registry
        Map<String, Integer> length = new java.util.HashMap<>(Map.of("AE", 23, "AT", 20, "BE", 16, "CH", 21, "DE", 22, "DK", 18, "EG", 29, "ES", 24, "GB", 22, "IE", 22));
        length.putAll(Map.of("JO", 30, "KW", 30, "NL", 18, "NO", 15, "PT", 25, "QA", 29, "SA", 24, "SE", 24));
        assertEquals(TestDataPool.IBAN_LAYOUTS.length, length.size());
        for (String country : length.keySet()) {
            for (int i = 0; i < 20; i++) {
                String iban = TestDataGenerator.getRandomBankAccountNumber(country);
                assertEquals(iban.length(), (int) length.get(country), iban);
                assertTrue(iban.startsWith(country), iban);
                assertEquals(TestDataGenerator.mod97(iban.substring(4) + iban.substring(0, 4)), 1, iban);
            }
        }
        assertEquals(TestDataGenerator.mod97("WEST12345698765432GB82"), 1, "the published example GB82 WEST 1234 5698 7654 32");
        for (int i = 0; i < N; i++) assertTrue(length.containsKey(TestDataGenerator.getRandomBankAccountNumber().substring(0, 2)));
        each(TestDataGenerator::getRandomSWIFTCode, "[A-Z]{4}[A-Z]{2}[A-Z0-9]{2}");
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomBankAccountNumber("XX"));
    }

    @Test
    public void passwordsFollowTheRequestedPolicy() {
        for (int i = 0; i < N; i++) {
            String p = TestDataGenerator.getRandomPassword();
            assertTrue(p.length() >= 12 && p.length() <= 16, p);
            assertTrue(p.matches(".*[a-z].*") && p.matches(".*[A-Z].*") && p.matches(".*\\d.*") && p.matches(".*[!@#$%&*?].*"), p);
            assertTrue(TestDataGenerator.getRandomPassword(5, 8, false, true, false).matches("(?=.*[a-z])(?=.*\\d)[a-z\\d]{5,8}"));
        }
        assertEquals(TestDataGenerator.getRandomPassword(4, 4, true, true, true).length(), 4);
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomPassword(3, 8, true, true, true));
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomPassword(9, 8, true, true, true));
    }

    @Test
    public void placesAreRealAndFitTogether() {
        Set<String> cities = new HashSet<>();
        for (TestDataPool.Place p : TestDataPool.PLACES) assertTrue(cities.add(p.city() + p.stateCode()) && p.stateCode().length() == 2 && p.zipPrefix().length() == 3, p.toString());
        for (int i = 0; i < N; i++) {
            String a = TestDataGenerator.getRandomAddress();
            assertTrue(Arrays.stream(TestDataPool.PLACES).anyMatch(p -> a.matches("\\d+ .+, " + p.city() + ", " + p.stateCode() + " " + p.zipPrefix() + "\\d{2}")), a);
            double lat = Double.parseDouble(TestDataGenerator.getRandomLatitude()), lon = Double.parseDouble(TestDataGenerator.getRandomLongitude());
            assertTrue(Math.abs(lat) <= 90 && Math.abs(lon) <= 180, lat + " " + lon);
            assertNotNull(ZoneId.of(TestDataGenerator.getRandomTimeZone()));
            assertTrue(List.of(Locale.getISOCountries()).contains(TestDataGenerator.getRandomCountryCode()));
            assertFalse(TestDataGenerator.getRandomCountry().matches("[A-Z]{2}"), "a name and not a code");
            assertNotNull(Currency.getInstance(TestDataGenerator.getRandomCurrencyCode()));
        }
        assertEquals(TestDataGenerator.flag("EG"), "\ud83c\uddea\ud83c\uddec");
        assertEquals(TestDataGenerator.getRandomCountryFlagEmoji().codePointCount(0, 4), 2);
    }

    @Test
    public void aPersonIsConsistent() {
        for (int i = 0; i < N; i++) {
            Person p = TestDataGenerator.getRandomPerson();
            assertEquals(p.fullName(), p.firstName() + " " + p.lastName());
            assertTrue(p.username().startsWith(p.firstName().toLowerCase(Locale.ROOT) + "."), p.toString());
            assertTrue(p.email().startsWith(p.username() + "@example."), p.toString());
            assertTrue(Arrays.stream(TestDataPool.PLACES).anyMatch(x -> x.city().equals(p.city()) && x.state().equals(p.state()) && p.zipCode().startsWith(x.zipPrefix())), p.toString());
            int age = Period.between(p.birthDate(), LocalDate.now()).getYears();
            assertTrue(age >= 18 && age <= 65, "age " + age);
        }
    }

    @Test
    public void agesAndDatesStayInTheirRange() {
        Set<Integer> ages = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            int age = Period.between(TestDataGenerator.getRandomBirthDate(20, 22), LocalDate.now()).getYears();
            assertTrue(age >= 20 && age <= 22, "age " + age);
            ages.add(age);
        }
        assertEquals(ages, Set.of(20, 21, 22), "every allowed age occurs");
        LocalDate day = LocalDate.of(2024, 2, 29);
        assertEquals(TestDataGenerator.getRandomDateBetween(day, day), day);
        for (int i = 0; i < N; i++) {
            assertTrue(TestDataGenerator.getRandomFutureDate(3).isAfter(LocalDate.now()));
            assertTrue(TestDataGenerator.getRandomPastDate(3).isBefore(LocalDate.now()));
        }
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomDateBetween(day, day.minusDays(1)));
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomBirthDate(30, 20));
    }

    @Test
    public void numbersCoverTheirWholeRange() {
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 2000; i++) seen.add(TestDataGenerator.getRandomInt(-2, 2));
        assertEquals(seen, Set.of(-2, -1, 0, 1, 2));
        assertEquals(TestDataGenerator.getRandomInt(Integer.MAX_VALUE, Integer.MAX_VALUE), Integer.MAX_VALUE);
        TestDataGenerator.getRandomInt(Integer.MIN_VALUE, Integer.MAX_VALUE);   // must not overflow
        for (int i = 0; i < N; i++) {
            double d = TestDataGenerator.getRandomDouble(1.005, 1.007, 2);
            assertTrue(d >= 1.005 && d <= 1.007, "rounding must not leave the range: " + d);
        }
        each(TestDataGenerator::getRandomProductPrice, "\\d{1,4}\\.\\d{2}");
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomInt(2, 1));
    }

    @Test
    public void pricesAndCoordinatesDoNotDependOnTheLocale() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"));
            each(TestDataGenerator::getRandomProductPrice, "[0-9]{1,4}\\.[0-9]{2}");
            each(TestDataGenerator::getRandomLatitude, "-?[0-9]{1,2}\\.[0-9]{6}");
            each(TestDataGenerator::getRandomBankAccountNumber, "[A-Z]{2}[0-9]{2}[A-Z0-9]{11,}");
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            each(TestDataGenerator::getRandomUsername, "[a-z]+\\.[a-z]+[0-9]+");   // "I" must become "i"
        } finally {
            Locale.setDefault(before);
        }
    }

    @Test
    public void theSameSeedGivesTheSameValues() {
        Callable<List<Object>> sequence = () -> {
            List<Object> v = new ArrayList<>();
            for (int i = 0; i < 20; i++) v.addAll(List.of(TestDataGenerator.getRandomPerson(), TestDataGenerator.getRandomPassword(), TestDataGenerator.getRandomUUID(),
                    TestDataGenerator.getRandomCreditCardNumber(), TestDataGenerator.getRandomCountry(), TestDataGenerator.getRandomParagraph()));
            return v;
        };
        try {
            TestDataGenerator.setSeed(42);
            List<Object> first = sequence.call();
            assertNotEquals(sequence.call(), first, "the sequence goes on");
            TestDataGenerator.setSeed(42);
            assertEquals(sequence.call(), first);
            TestDataGenerator.setSeed(43);
            assertNotEquals(sequence.call(), first);
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            TestDataGenerator.clearSeed();
        }
    }

    @Test
    public void uniqueValuesAreUniqueAcrossThreads() throws Exception {
        Set<String> seen = ConcurrentHashMap.newKeySet();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Callable<Void>> jobs = new ArrayList<>();
            for (int t = 0; t < 8; t++) jobs.add(() -> {
                TestDataGenerator.setSeed(1);   // the same seed everywhere must not make "unique" values repeat
                for (int i = 0; i < 250; i++) { assertTrue(seen.add(TestDataGenerator.getUniqueEmail())); assertTrue(seen.add(TestDataGenerator.getUniqueUsername())); }
                return null;
            });
            for (var f : pool.invokeAll(jobs)) f.get();
        }
        assertEquals(seen.size(), 4000);
    }

    @Test
    public void textHelpersReturnTheRequestedShape() {
        each(() -> TestDataGenerator.getRandomFromTemplate("INV-####-??-*\\#"), "INV-\\d{4}-[A-Z]{2}-[A-Z0-9]#");
        each(() -> TestDataGenerator.getRandomAlphanumeric(12), "[A-Za-z0-9]{12}");
        each(() -> TestDataGenerator.getRandomAlphabetic(5), "[A-Za-z]{5}");
        each(() -> TestDataGenerator.getRandomNumeric(6), "\\d{6}");
        each(TestDataGenerator::getRandomHexColor, "#[0-9a-f]{6}");
        each(TestDataGenerator::getRandomUUID, "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
        each(() -> TestDataGenerator.getRandomSentence(3), "[A-Z][a-z]* [a-z]+ [a-z]+\\.");
        each(TestDataGenerator::getRandomArabicFullName, "\\p{IsArabic}+ \\p{IsArabic}+");
        assertEquals(TestDataGenerator.getRandomAlphanumeric(0), "");
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.getRandomNumeric(-1));
    }

    @Test
    public void picksComeFromTheGivenValues() {
        List<String> values = List.of("a", "b", "c");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < N; i++) {
            seen.add(TestDataGenerator.pickRandom(values));
            List<String> two = TestDataGenerator.pickRandom(values, 2);
            assertTrue(two.size() == 2 && !two.get(0).equals(two.get(1)) && values.containsAll(two), two.toString());
        }
        assertEquals(seen, new HashSet<>(values));
        assertNotNull(TestDataGenerator.getRandomEnum(CardType.class));
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.pickRandom(List.of()));
        assertThrows(IllegalArgumentException.class, () -> TestDataGenerator.pickRandom(values, 4));
    }

    @Test
    public void boundaryValuesSurroundTheLimits() {
        assertEquals(TestDataGenerator.getBoundaryNumbers(1, 100), List.of(0L, 1L, 2L, 99L, 100L, 101L));
        assertEquals(TestDataGenerator.getBoundaryNumbers(5, 5), List.of(4L, 5L, 6L));
        assertEquals(TestDataGenerator.getBoundaryNumbers(Long.MIN_VALUE, Long.MAX_VALUE).size(), 4, "no overflow at the ends");
        assertEquals(TestDataGenerator.getBoundaryStrings(0, 20).stream().map(String::length).toList(), List.of(0, 1, 19, 20, 21));
    }

    @DataProvider
    public Object[][] invalidEmails() {
        return TestDataGenerator.getInvalidEmails().stream().map(e -> new Object[]{e}).toArray(Object[][]::new);
    }

    @Test(dataProvider = "invalidEmails")
    public void invalidEmailsAreInvalid(String email) {
        String label = "[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?";
        String valid = "[A-Za-z0-9_%+-]+(\\.[A-Za-z0-9_%+-]+)*@" + label + "(\\." + label + ")+";
        assertFalse(email.matches(valid), email);
        assertTrue(TestDataGenerator.getRandomEmail().matches(valid), "the same rule accepts a generated address");
    }

    @Test
    public void wordListsHaveNoDuplicatesOrBlanks() throws IllegalAccessException {
        for (var f : TestDataPool.class.getDeclaredFields()) {
            f.setAccessible(true);
            if (!(f.get(null) instanceof String[] words)) continue;
            assertEquals(new HashSet<>(Arrays.asList(words)).size(), words.length, f.getName() + " has duplicates");
            for (String w : words) assertTrue(!w.isBlank() && w.equals(w.strip()), f.getName() + ": '" + w + "'");
        }
    }
}

package Ellithium.Utilities.generators;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Currency;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Generates random test data without any external library.
 * <p>
 * Every thread has its own source of randomness, so parallel tests do not affect each other. Call {@link #setSeed(long)}
 * to get the same values again, for example to repeat a failed test.
 * <p>
 * Contact data cannot reach a real person: e-mail addresses and websites use {@code example.com} and its siblings, which
 * are reserved for documentation, phone numbers use the fictional {@code 555-01xx} range and IPv4 addresses are private.
 * Card numbers, IBANs and other formatted values are well-formed (the check digits are right) but not issued.
 */
public class TestDataGenerator {

    private static final ThreadLocal<Random> RANDOM = ThreadLocal.withInitial(Random::new);
    private static final AtomicLong UNIQUE = new AtomicLong();

    private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
    private static final String DIGITS = "0123456789";
    private static final String SPECIALS = "!@#$%&*?";
    private static final String[] EMAIL_DOMAINS = {"example.com", "example.net", "example.org"};
    private static final int MIN_AGE = 18, MAX_AGE = 65;

    /** Card brands with the leading digits and the length of their numbers. */
    public enum CardType {
        VISA("4", 16), MASTERCARD("51", 16), AMEX("37", 15), DISCOVER("6011", 16);
        private final String prefix;
        private final int length;
        CardType(String prefix, int length) { this.prefix = prefix; this.length = length; }
    }

    /** One generated person. The username and the e-mail address are built from the name, and the city, state and ZIP code fit together. */
    public record Person(String firstName, String lastName, String username, String email, String phoneNumber, LocalDate birthDate,
                         String streetAddress, String city, String state, String zipCode) {
        public String fullName() { return firstName + " " + lastName; }
    }

    // ------------------------------------------------------------------ control and choice

    /** Makes the values of the current thread repeatable: the same seed gives the same sequence. Values named "unique" are not affected. */
    public static void setSeed(long seed) { RANDOM.get().setSeed(seed); }

    /** Ends the repeatable sequence of the current thread. */
    public static void clearSeed() { RANDOM.remove(); }

    private static Random random() { return RANDOM.get(); }

    private static void log(String what) { Reporter.log("Generating random " + what, LogLevel.INFO_BLUE); }

    private static String pick(String[] values) { return values[random().nextInt(values.length)]; }

    private static int between(int min, int max) {
        if (min > max) throw new IllegalArgumentException("min " + min + " is greater than max " + max);
        return (int) random().nextLong(min, (long) max + 1);
    }

    private static String chars(String alphabet, int length) {
        if (length < 0) throw new IllegalArgumentException("length must not be negative: " + length);
        StringBuilder s = new StringBuilder(length);
        for (int i = 0; i < length; i++) s.append(alphabet.charAt(random().nextInt(alphabet.length())));
        return s.toString();
    }

    private static String capitalize(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private static String slug(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", ""); }

    /** Returns one of the given values. */
    @SafeVarargs
    public static <T> T pickRandom(T... values) {
        if (values == null || values.length == 0) throw new IllegalArgumentException("Nothing to pick from");
        return values[random().nextInt(values.length)];
    }

    /** Returns one element of the collection. */
    public static <T> T pickRandom(Collection<T> values) {
        if (values == null || values.isEmpty()) throw new IllegalArgumentException("Nothing to pick from");
        return new ArrayList<>(values).get(random().nextInt(values.size()));
    }

    /** Returns {@code count} different elements of the collection in random order. */
    public static <T> List<T> pickRandom(Collection<T> values, int count) {
        if (values == null || count < 0 || count > values.size()) throw new IllegalArgumentException("Cannot pick " + count + " elements");
        List<T> shuffled = new ArrayList<>(values);
        Collections.shuffle(shuffled, random());
        return new ArrayList<>(shuffled.subList(0, count));
    }

    /** Returns one constant of the enum. */
    public static <E extends Enum<E>> E getRandomEnum(Class<E> type) { return pickRandom(type.getEnumConstants()); }

    // ------------------------------------------------------------------ people

    public static String getRandomFullName() {
        log("FullName");
        return pick(TestDataPool.FIRST_NAMES) + " " + pick(TestDataPool.LAST_NAMES);
    }

    public static String getRandomFirstName() {
        log("FirstName");
        return pick(TestDataPool.FIRST_NAMES);
    }

    public static String getRandomLastName() {
        log("LastName");
        return pick(TestDataPool.LAST_NAMES);
    }

    /** An Arabic full name, for right-to-left and non-Latin input. */
    public static String getRandomArabicFullName() {
        log("ArabicFullName");
        return pick(TestDataPool.ARABIC_FIRST_NAMES) + " " + pick(TestDataPool.ARABIC_LAST_NAMES);
    }

    /** A whole person whose values belong together. */
    public static Person getRandomPerson() {
        log("Person");
        String first = pick(TestDataPool.FIRST_NAMES), last = pick(TestDataPool.LAST_NAMES);
        String user = username(first, last);
        TestDataPool.Place place = place();
        return new Person(first, last, user, user + "@" + pick(EMAIL_DOMAINS), phoneNumber(), birthDate(MIN_AGE, MAX_AGE),
                streetAddress(), place.city(), place.state(), zipCode(place));
    }

    public static String getRandomUsername() {
        log("Username");
        return username(pick(TestDataPool.FIRST_NAMES), pick(TestDataPool.LAST_NAMES));
    }

    private static String username(String first, String last) { return slug(first) + "." + slug(last) + between(1, 9999); }

    /** A username that no other call returns, for sign-up tests. */
    public static String getUniqueUsername() {
        log("unique Username");
        return "user" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return Long.toString(System.currentTimeMillis(), 36) + Long.toString(UNIQUE.incrementAndGet(), 36)
                + UUID.randomUUID().toString().substring(0, 4);
    }

    /** A password of 12 to 16 characters with at least one upper-case letter, lower-case letter, digit and special character. */
    public static String getRandomPassword() {
        log("Password");
        return password(12, 16, true, true, true);
    }

    /**
     * A password for a given policy. Lower-case letters are always included.
     * @param minLength shortest length, at least one character for each requested kind
     * @param maxLength longest length
     */
    public static String getRandomPassword(int minLength, int maxLength, boolean upperCase, boolean digits, boolean specialCharacters) {
        log("Password");
        return password(minLength, maxLength, upperCase, digits, specialCharacters);
    }

    private static String password(int min, int max, boolean upper, boolean digits, boolean special) {
        List<String> kinds = new ArrayList<>(List.of(LOWER));
        if (upper) kinds.add(UPPER);
        if (digits) kinds.add(DIGITS);
        if (special) kinds.add(SPECIALS);
        if (min < kinds.size()) throw new IllegalArgumentException("A password with these characters needs at least " + kinds.size() + " places");
        List<Character> out = new ArrayList<>();
        for (String k : kinds) out.add(chars(k, 1).charAt(0));
        String all = String.join("", kinds);
        for (int n = between(min, max); out.size() < n; ) out.add(chars(all, 1).charAt(0));
        Collections.shuffle(out, random());
        StringBuilder s = new StringBuilder();
        out.forEach(s::append);
        return s.toString();
    }

    public static String getRandomPhoneNumber() {
        log("PhoneNumber");
        return phoneNumber();
    }

    private static String phoneNumber() {
        return "(" + pick(TestDataPool.AREA_CODES) + ") 555-01" + chars(DIGITS, 2);
    }

    /** The birth date of an adult of 18 to 65 years, in the format of {@link Date#toString()}. */
    public static String getRandomBirthDate() {
        log("BirthDate");
        return Date.from(birthDate(MIN_AGE, MAX_AGE).atTime(time()).atZone(ZoneId.systemDefault()).toInstant()).toString();
    }

    /** The birth date of a person who is between {@code minAge} and {@code maxAge} years old today. */
    public static LocalDate getRandomBirthDate(int minAge, int maxAge) {
        log("BirthDate");
        return birthDate(minAge, maxAge);
    }

    private static LocalDate birthDate(int minAge, int maxAge) {
        if (minAge < 0 || minAge > maxAge) throw new IllegalArgumentException("Invalid ages: " + minAge + " to " + maxAge);
        LocalDate today = LocalDate.now();
        return dateBetween(today.minusYears(maxAge + 1L).plusDays(1), today.minusYears(minAge));
    }

    public static String getRandomJobTitle() {
        log("JobTitle");
        return pick(TestDataPool.JOB_LEVELS) + " " + pick(TestDataPool.JOB_FIELDS) + " " + pick(TestDataPool.JOB_ROLES);
    }

    public static String getRandomFunnyName() {
        log("FunnyName");
        return pick(TestDataPool.FUNNY_NAMES);
    }

    // ------------------------------------------------------------------ internet

    public static String getRandomEmail() {
        log("Email");
        return username(pick(TestDataPool.FIRST_NAMES), pick(TestDataPool.LAST_NAMES)) + "@" + pick(EMAIL_DOMAINS);
    }

    /** An e-mail address at your own domain, for example a test mailbox. */
    public static String getRandomEmail(String domain) {
        if (domain == null || domain.isBlank()) throw new IllegalArgumentException("The domain must not be empty");
        log("Email");
        return username(pick(TestDataPool.FIRST_NAMES), pick(TestDataPool.LAST_NAMES)) + "@" + domain.trim();
    }

    /** An e-mail address that no other call returns, for sign-up tests. */
    public static String getUniqueEmail() {
        log("unique Email");
        return "user" + uniqueSuffix() + "@example.com";
    }

    public static String getRandomWebsite() {
        log("Website");
        return "www." + domainName();
    }

    /** An https URL with a path. */
    public static String getRandomUrl() {
        log("Url");
        return "https://www." + domainName() + "/" + pick(TestDataPool.LOREM) + "/" + between(1, 9999);
    }

    private static String domainName() {
        return slug(pick(TestDataPool.COMPANY_WORDS)) + "-" + slug(pick(TestDataPool.JOB_FIELDS)) + "." + pick(EMAIL_DOMAINS);
    }

    /** A private IPv4 address (10.0.0.0/8). */
    public static String getRandomIPAddress() {
        log("IPAddress");
        return "10." + between(0, 255) + "." + between(0, 255) + "." + between(1, 254);
    }

    /** An IPv6 address of the documentation range 2001:db8::/32. */
    public static String getRandomIPv6Address() {
        log("IPv6Address");
        StringBuilder s = new StringBuilder("2001:db8");
        for (int i = 0; i < 6; i++) s.append(':').append(Integer.toHexString(between(0, 0xffff)));
        return s.toString();
    }

    /** A locally administered MAC address, which no manufacturer uses. */
    public static String getRandomMacAddress() {
        log("MacAddress");
        StringBuilder s = new StringBuilder("02");
        for (int i = 0; i < 5; i++) s.append(String.format(Locale.ROOT, ":%02x", between(0, 255)));
        return s.toString();
    }

    public static String getRandomUserAgent() {
        log("UserAgent");
        return pick(TestDataPool.USER_AGENTS);
    }

    // ------------------------------------------------------------------ places

    private static TestDataPool.Place place() { return TestDataPool.PLACES[random().nextInt(TestDataPool.PLACES.length)]; }

    private static String streetAddress() {
        return between(1, 9999) + " " + pick(TestDataPool.STREET_NAMES) + " " + pick(TestDataPool.STREET_TYPES);
    }

    private static String zipCode(TestDataPool.Place place) { return place.zipPrefix() + chars(DIGITS, 2); }

    /** A US address whose city, state and ZIP code fit together. */
    public static String getRandomAddress() {
        log("Address");
        TestDataPool.Place p = place();
        return streetAddress() + ", " + p.city() + ", " + p.stateCode() + " " + zipCode(p);
    }

    public static String getRandomCity() {
        log("City");
        return place().city();
    }

    public static String getRandomState() {
        log("State");
        return place().state();
    }

    public static String getRandomZipCode() {
        log("ZipCode");
        return zipCode(place());
    }

    public static String getRandomBuildingNumber() {
        log("BuildingNumber");
        return String.valueOf(between(1, 9999));
    }

    public static String getRandomStreetName() {
        log("StreetName");
        return pick(TestDataPool.STREET_NAMES) + " " + pick(TestDataPool.STREET_TYPES);
    }

    public static String getRandomStreetAddress() {
        log("StreetAddress");
        return streetAddress();
    }

    public static String getRandomCountry() {
        log("Country");
        return Locale.of("", pick(Locale.getISOCountries())).getDisplayCountry(Locale.ENGLISH);
    }

    /** A two-letter ISO country code. */
    public static String getRandomCountryCode() {
        log("CountryCode");
        return pick(Locale.getISOCountries());
    }

    public static String getRandomCountryFlagEmoji() {
        log("CountryFlagEmoji");
        return flag(pick(Locale.getISOCountries()));
    }

    /** The flag of a country is its two letters written as regional indicator symbols. */
    static String flag(String countryCode) {
        return countryCode.chars().collect(StringBuilder::new, (s, c) -> s.appendCodePoint(0x1F1E6 + c - 'A'), StringBuilder::append).toString();
    }

    public static String getRandomLatitude() {
        log("Latitude");
        return String.format(Locale.ROOT, "%.6f", random().nextDouble(-90, 90));
    }

    public static String getRandomLongitude() {
        log("Longitude");
        return String.format(Locale.ROOT, "%.6f", random().nextDouble(-180, 180));
    }

    public static String getRandomTimeZone() {
        log("TimeZone");
        return pick(TestDataPool.TIME_ZONES);
    }

    // ------------------------------------------------------------------ business and money

    public static String getRandomCompany() {
        log("Company");
        return pick(TestDataPool.COMPANY_WORDS) + " " + pick(TestDataPool.COMPANY_SUFFIXES);
    }

    public static String getRandomCompanyIndustry() {
        log("CompanyIndustry");
        return pick(TestDataPool.INDUSTRIES);
    }

    public static String getRandomCompanyCatchPhrase() {
        log("CompanyCatchPhrase");
        return pick(TestDataPool.PHRASE_ADJECTIVES) + " " + pick(TestDataPool.PHRASE_DESCRIPTORS) + " " + pick(TestDataPool.PHRASE_NOUNS);
    }

    public static String getRandomProductName() {
        log("ProductName");
        return pick(TestDataPool.PRODUCT_ADJECTIVES) + " " + pick(TestDataPool.MATERIALS) + " " + pick(TestDataPool.PRODUCTS);
    }

    /** A price between 0.01 and 1000.00 with a decimal point in every locale. */
    public static String getRandomProductPrice() {
        log("ProductPrice");
        return BigDecimal.valueOf(between(1, 100_000), 2).toPlainString();
    }

    public static String getRandomProductMaterial() {
        log("ProductMaterial");
        return pick(TestDataPool.MATERIALS);
    }

    public static String getRandomDepartment() {
        log("Department");
        return pick(TestDataPool.DEPARTMENTS);
    }

    /** A card number in groups of four with a valid check digit. */
    public static String getRandomCreditCardNumber() {
        log("CreditCardNumber");
        return cardNumber(pickRandom(CardType.VISA, CardType.MASTERCARD, CardType.DISCOVER)).replaceAll("(\\d{4})(?=\\d)", "$1-");
    }

    /** A card number of one brand, digits only, with a valid check digit. */
    public static String getRandomCreditCardNumber(CardType type) {
        log("CreditCardNumber");
        return cardNumber(type);
    }

    private static String cardNumber(CardType type) {
        String body = type.prefix + chars(DIGITS, type.length - type.prefix.length() - 1);
        int sum = 0;
        for (int i = 0; i < body.length(); i++) {   // Luhn: from the right, every second digit is doubled, starting next to the check digit
            int d = body.charAt(body.length() - 1 - i) - '0';
            if (i % 2 == 0) { d *= 2; if (d > 9) d -= 9; }
            sum += d;
        }
        return body + (10 - sum % 10) % 10;
    }

    /** The last day of a month within the next five years, as yyyy-MM-dd. */
    public static String getRandomCreditCardExpiry() {
        log("CreditCardExpiry");
        LocalDate month = LocalDate.now().plusMonths(between(1, 60));
        return month.withDayOfMonth(month.lengthOfMonth()).toString();
    }

    /** A security code: four digits for American Express and three for the others. */
    public static String getRandomCreditCardCvv(CardType type) {
        log("CreditCardCvv");
        return chars(DIGITS, type == CardType.AMEX ? 4 : 3);
    }

    /** An IBAN with valid check digits. */
    public static String getRandomBankAccountNumber() {
        log("BankAccountNumber");
        return iban(TestDataPool.IBAN_LAYOUTS[random().nextInt(TestDataPool.IBAN_LAYOUTS.length)]);
    }

    /** An IBAN of one country, given by its two-letter code. */
    public static String getRandomBankAccountNumber(String countryCode) {
        log("BankAccountNumber");
        for (String[] layout : TestDataPool.IBAN_LAYOUTS) if (layout[0].equalsIgnoreCase(countryCode)) return iban(layout);
        throw new IllegalArgumentException("No IBAN layout for country " + countryCode);
    }

    private static String iban(String[] layout) {
        StringBuilder account = new StringBuilder();
        for (char c : layout[1].toCharArray()) account.append(chars(c == 'A' ? UPPER : DIGITS, 1));
        int check = 98 - mod97(account + layout[0] + "00");
        return layout[0] + String.format(Locale.ROOT, "%02d", check) + account;
    }

    /** The remainder of an IBAN whose first four characters were moved to its end; letters count as 10 to 35. */
    static int mod97(String rearranged) {
        StringBuilder digits = new StringBuilder();
        for (char c : rearranged.toCharArray()) digits.append(Character.getNumericValue(c));
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue();
    }

    /** A bank identifier code of 8 characters. */
    public static String getRandomSWIFTCode() {
        log("SWIFTCode");
        return chars(UPPER, 4) + pick(Locale.getISOCountries()) + chars(UPPER + DIGITS, 2);
    }

    private static Currency currency() {
        while (true) {   // a few territories, such as Antarctica, have no currency
            Currency c = Currency.getInstance(Locale.of("", pick(Locale.getISOCountries())));
            if (c != null) return c;
        }
    }

    public static String getRandomCurrencyCode() {
        log("CurrencyCode");
        return currency().getCurrencyCode();
    }

    public static String getRandomCurrencyName() {
        log("CurrencyName");
        return currency().getDisplayName(Locale.ENGLISH);
    }

    // ------------------------------------------------------------------ words

    public static String getMedicineName() {
        log("MedicineName");
        return pick(TestDataPool.MEDICINES);
    }

    public static String getRandomUniversity() {
        log("University");
        return pick(TestDataPool.COMPANY_WORDS) + " " + pickRandom("University", "College", "Institute of Technology", "State University");
    }

    public static String getRandomDegree() {
        log("Degree");
        return pick(TestDataPool.DEGREES) + " in " + pick(TestDataPool.DEGREE_FIELDS);
    }

    public static String getRandomAnimal() {
        log("Animal");
        return pick(TestDataPool.ANIMALS);
    }

    public static String getRandomColor() {
        log("Color");
        return pick(TestDataPool.COLORS);
    }

    /** A color as #rrggbb. */
    public static String getRandomHexColor() {
        log("HexColor");
        return "#" + chars("0123456789abcdef", 6);
    }

    public static String getRandomBook() {
        log("Book");
        return pick(TestDataPool.BOOKS);
    }

    public static String getRandomQuote() {
        log("Quote");
        return pick(TestDataPool.PROVERBS);
    }

    public static String getRandomWord() {
        log("Word");
        return pick(TestDataPool.LOREM);
    }

    public static String getRandomSentence() {
        log("Sentence");
        return sentence(between(4, 12));
    }

    public static String getRandomSentence(int words) {
        if (words < 1) throw new IllegalArgumentException("A sentence needs at least one word");
        log("Sentence");
        return sentence(words);
    }

    private static String sentence(int words) {
        List<String> w = new ArrayList<>();
        for (int i = 0; i < words; i++) w.add(pick(TestDataPool.LOREM));
        return capitalize(String.join(" ", w)) + ".";
    }

    public static String getRandomParagraph() {
        log("Paragraph");
        List<String> s = new ArrayList<>();
        for (int i = between(3, 6); i > 0; i--) s.add(sentence(between(4, 12)));
        return String.join(" ", s);
    }

    // ------------------------------------------------------------------ numbers, text and identifiers

    /** A whole number between {@code min} and {@code max}, both included. */
    public static int getRandomInt(int min, int max) {
        log("Int");
        return between(min, max);
    }

    /** A decimal number between {@code min} and {@code max}, both included, rounded to {@code decimals} places. */
    public static double getRandomDouble(double min, double max, int decimals) {
        if (!(min <= max) || decimals < 0) throw new IllegalArgumentException("Invalid range or number of decimals");
        log("Double");
        double v = min == max ? min : random().nextDouble(min, max);
        double r = BigDecimal.valueOf(v).setScale(decimals, RoundingMode.HALF_UP).doubleValue();
        return Math.max(min, Math.min(max, r));
    }

    public static boolean getRandomBoolean() {
        log("Boolean");
        return random().nextBoolean();
    }

    /** Letters and digits. */
    public static String getRandomAlphanumeric(int length) {
        log("Alphanumeric");
        return chars(UPPER + LOWER + DIGITS, length);
    }

    public static String getRandomAlphabetic(int length) {
        log("Alphabetic");
        return chars(UPPER + LOWER, length);
    }

    /** Digits only; the first one can be zero. */
    public static String getRandomNumeric(int length) {
        log("Numeric");
        return chars(DIGITS, length);
    }

    public static String getRandomUUID() {
        log("UUID");
        byte[] seed = new byte[16];
        random().nextBytes(seed);
        return UUID.nameUUIDFromBytes(seed).toString();
    }

    /**
     * Fills a template: {@code #} becomes a digit, {@code ?} an upper-case letter and {@code *} one of both. A backslash keeps
     * the next character. Example: {@code "INV-####-??"}.
     */
    public static String getRandomFromTemplate(String template) {
        if (template == null) throw new IllegalArgumentException("The template must not be null");
        log("value from template");
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            switch (c) {
                case '#' -> s.append(chars(DIGITS, 1));
                case '?' -> s.append(chars(UPPER, 1));
                case '*' -> s.append(chars(UPPER + DIGITS, 1));
                case '\\' -> { if (++i < template.length()) s.append(template.charAt(i)); }
                default -> s.append(c);
            }
        }
        return s.toString();
    }

    // ------------------------------------------------------------------ dates

    public static String getTimeStamp() {
        String timestamp = new SimpleDateFormat("yyyy-MM-dd-h-m-ssa").format(new Date());
        Reporter.log("Getting Timestamp: " + timestamp, LogLevel.DEBUG);
        return timestamp;
    }

    public static String getDayDateStamp() {
        String timestamp = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
        Reporter.log("Getting Date: " + timestamp, LogLevel.INFO_BLUE);
        return timestamp;
    }

    private static LocalDate dateBetween(LocalDate from, LocalDate to) {
        if (from.isAfter(to)) throw new IllegalArgumentException(from + " is after " + to);
        return from.plusDays(random().nextLong(ChronoUnit.DAYS.between(from, to) + 1));
    }

    private static LocalTime time() { return LocalTime.ofSecondOfDay(between(0, 86_399)); }

    /** A date between the two dates, both included. */
    public static LocalDate getRandomDateBetween(LocalDate from, LocalDate to) {
        log("Date");
        return dateBetween(from, to);
    }

    /** A date 1 to {@code maxDays} days after today. */
    public static LocalDate getRandomFutureDate(int maxDays) {
        if (maxDays < 1) throw new IllegalArgumentException("maxDays must be at least 1");
        log("FutureDate");
        return dateBetween(LocalDate.now().plusDays(1), LocalDate.now().plusDays(maxDays));
    }

    /** A date 1 to {@code maxDays} days before today. */
    public static LocalDate getRandomPastDate(int maxDays) {
        if (maxDays < 1) throw new IllegalArgumentException("maxDays must be at least 1");
        log("PastDate");
        return dateBetween(LocalDate.now().minusDays(maxDays), LocalDate.now().minusDays(1));
    }

    public static LocalTime getRandomTime() {
        log("Time");
        return time();
    }

    // ------------------------------------------------------------------ values for negative tests

    /** The values around the limits of an accepted range: below, on and above both limits. */
    public static List<Long> getBoundaryNumbers(long min, long max) {
        if (min > max) throw new IllegalArgumentException("min " + min + " is greater than max " + max);
        Set<Long> v = new LinkedHashSet<>();
        if (min > Long.MIN_VALUE) v.add(min - 1);
        v.add(min);
        if (min < max) { v.add(min + 1); v.add(max - 1); }
        v.add(max);
        if (max < Long.MAX_VALUE) v.add(max + 1);
        return new ArrayList<>(v);
    }

    /** Texts whose lengths are around the limits of an accepted length: below, on and above both limits. */
    public static List<String> getBoundaryStrings(int minLength, int maxLength) {
        if (minLength < 0) throw new IllegalArgumentException("minLength must not be negative");
        List<String> v = new ArrayList<>();
        for (long n : getBoundaryNumbers(minLength, maxLength)) if (n >= 0) v.add(chars(LOWER, (int) n));
        return v;
    }

    /** Malformed e-mail addresses that a form should reject. */
    public static List<String> getInvalidEmails() {
        return List.of("", " ", "plainaddress", "@example.com", "user@", "user@@example.com", "user name@example.com", "user@example..com",
                ".user@example.com", "user.@example.com", "user@-example.com", "user@example.com,other@example.com");
    }

    /** Texts that often break input handling: quotes, markup, other scripts, emoji, invisible and very wide characters. */
    public static List<String> getSpecialTexts() {
        return List.of("O'Brien", "\"quoted\"", "a & b < c > d", "100% \\ / | ;", "  spaces around  ", "tab\tand\nnewline",
                "\u0645\u0631\u062d\u0628\u0627", "\u4f60\u597d", "Stra\u00dfe caf\u00e9", "\ud83d\ude00\ud83d\udc4d\ud83c\udffd",
                "zero\u200bwidth", "right\u202eto-left override", "null", "undefined", "-1", "1e309");
    }

    /** Common SQL injection texts, for checking that your own application handles them as plain text. */
    public static List<String> getSqlInjectionTexts() {
        return List.of("' OR '1'='1", "' OR 1=1 --", "\" OR \"\"=\"", "'; SELECT 1; --", "1 UNION SELECT NULL", "admin'--");
    }

    /** Common script injection texts, for checking that your own application escapes them. */
    public static List<String> getScriptInjectionTexts() {
        return List.of("<script>alert(1)</script>", "\"><img src=x onerror=alert(1)>", "<svg onload=alert(1)>", "javascript:alert(1)",
                "'\"><b>bold</b>", "{{7*7}}");
    }
}

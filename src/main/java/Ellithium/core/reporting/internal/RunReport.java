package Ellithium.core.reporting.internal;

import org.openqa.selenium.WebDriver;
import org.testng.ITestResult;

import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Connects the reports of one run with each other. The ids of the run, the tests and the heals appear only in reports:
 * nothing that Ellithium stores for later runs holds them, and healing never looks at them.
 */
public final class RunReport {

    /** Goes up when a field of a report changes its meaning or disappears. New fields do not change it. */
    public static final int SCHEMA_VERSION = 1;

    /** Lets a tool that starts the tests choose the id, so that it knows it from the beginning. */
    public static final String RUN_ID_PROPERTY = "ellithium.run.id";

    private static final String RUN_ID = chooseRunId(System.getProperty(RUN_ID_PROPERTY));
    private static final AtomicInteger HEALS = new AtomicInteger();
    /** The name of a test inside this run, and its id. */
    private static final Map<String, String> TEST_IDS = new ConcurrentHashMap<>();

    private RunReport() {
    }

    public static String runId() {
        return RUN_ID;
    }

    static String chooseRunId(String wanted) {
        if (wanted != null && wanted.matches("[A-Za-z0-9._-]{1,80}")) {
            return wanted;
        }
        String time = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now());
        return time + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    /** Different for every heal, also when two tests share a locator. */
    public static String nextHealId() {
        return RUN_ID + "-h" + HEALS.incrementAndGet();
    }

    /**
     * The same in every run: class and method, and for a test with parameters a short fingerprint of their values. The
     * values themselves stay out of it, because they can be secrets.
     */
    public static String testId(ITestResult result) {
        String owner = result.getTestClass() == null ? "" : result.getTestClass().getName() + ".";
        String id = owner + result.getName();
        Object[] parameters = result.getParameters();
        return parameters == null || parameters.length == 0 ? id : id + "#" + fingerprint(text(parameters));
    }

    /** @param nameInRun the name that logs and heals use for this test while it runs */
    public static void testStarted(ITestResult result, String nameInRun) {
        TEST_IDS.put(nameInRun, testId(result));
    }

    /** The id of a test, or the given name when this run does not know it. */
    public static String testIdOf(String nameInRun) {
        return nameInRun == null ? null : TEST_IDS.getOrDefault(nameInRun, nameInRun);
    }

    /** A text that is the same in the next run. An object without a text of its own is known by its class. */
    private static String text(Object value) {
        if (value == null) {
            return "null";
        }
        if (value.getClass().isArray()) {
            StringBuilder parts = new StringBuilder("[");
            for (int i = 0; i < Array.getLength(value); i++) {
                parts.append(text(Array.get(value, i))).append('\u001f');
            }
            return parts.append(']').toString();
        }
        try {
            boolean ownText = value.getClass().getMethod("toString").getDeclaringClass() != Object.class;
            return ownText && !(value instanceof WebDriver) ? value.toString() : value.getClass().getName();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return value.getClass().getName();
        }
    }

    private static String fingerprint(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }
}

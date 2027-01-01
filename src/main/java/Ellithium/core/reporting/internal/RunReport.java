package Ellithium.core.reporting.internal;

import Ellithium.config.management.ConfigContext;
import Ellithium.core.ai.internal.AtomicFiles;
import Ellithium.core.logging.Logger;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.cucumber.testng.PickleWrapper;
import org.openqa.selenium.WebDriver;
import org.testng.ITestResult;

import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Connects the reports of one run with each other and sums the run up in {@code run-summary.json} in the output folder.
 * The ids of the run, the tests and the heals appear only in reports: nothing that Ellithium stores for later runs holds
 * them, and healing never looks at them.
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

    private static final Summary SUMMARY = new Summary(Path.of(ConfigContext.getOutputFolder(), "run-summary.json"));

    private RunReport() {
    }

    /** The summary of this run. */
    public static Summary summary() {
        return SUMMARY;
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

    /**
     * What one run did. The file exists from the beginning with the state {@code running}. Only the very last step writes
     * {@code finished}, so a run that crashed or was killed never looks complete.
     */
    public static final class Summary {

        private static final int ERROR_LIMIT = 500;
        private static final Gson GSON = new GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create();

        private final Path file;
        private final Collection<TestEntry> tests = new ConcurrentLinkedQueue<>();
        private final Collection<FailedSetup> configurationFailures = new ConcurrentLinkedQueue<>();
        private final Collection<Step> steps = new ConcurrentLinkedQueue<>();
        private final Map<String, Integer> earlierAttempts = new ConcurrentHashMap<>();
        private final AtomicInteger retriedAttempts = new AtomicInteger();
        private volatile Instant startedAt;

        /** One test and its result. Earlier attempts only raise the number of attempts. */
        private record TestEntry(String id, String className, String name, String status, int attempts, long durationMs,
                                 String error) {
        }

        private record FailedSetup(String name, String error) {
        }

        private record Step(String name, boolean ok, long durationMs, String error) {
        }

        public Summary(Path file) {
            this.file = file;
        }

        /** Several suites can run one after the other in the same Java process. They belong to the same run. */
        public void begin() {
            if (startedAt == null) {
                startedAt = Instant.now();
            }
            steps.clear();
            write("running", null);
        }

        public void passed(ITestResult result) {
            add(result, "passed");
        }

        public void failed(ITestResult result) {
            add(result, "failed");
        }

        /** TestNG also calls an attempt that it repeats skipped. */
        public void skipped(ITestResult result) {
            if (result.wasRetried()) {
                retriedAttempts.incrementAndGet();
                earlierAttempts.merge(testId(result), 1, Integer::sum);
            } else {
                add(result, "skipped");
            }
        }

        /** A failed {@code @Before...} or {@code @After...} method. The tests behind it are only skipped. */
        public void configurationFailed(ITestResult result) {
            configurationFailures.add(new FailedSetup(testId(result), error(result)));
        }

        private void add(ITestResult result, String status) {
            String id = testId(result);
            Integer earlier = earlierAttempts.remove(id);
            String className = result.getTestClass() == null ? null : result.getTestClass().getName();
            long duration = Math.max(0, result.getEndMillis() - result.getStartMillis());
            tests.add(new TestEntry(id, className, name(result), status, earlier == null ? 1 : earlier + 1, duration, error(result)));
        }

        /** The name of the scenario for a Cucumber test, because its method is always the same. */
        private static String name(ITestResult result) {
            Object[] parameters = result.getParameters();
            if (parameters != null && parameters.length > 0 && parameters[0] instanceof PickleWrapper scenario) {
                return scenario.getPickle().getName();
            }
            return result.getName();
        }

        private static String error(ITestResult result) {
            Throwable cause = result.getThrowable();
            return cause == null ? null : describe(cause);
        }

        private static String describe(Throwable cause) {
            String text = cause.toString();
            return text.length() <= ERROR_LIMIT ? text : text.substring(0, ERROR_LIMIT) + "...";
        }

        /** One step after the last test. If it fails, the others still run, and the summary says what went wrong. */
        public void step(String name, Runnable action) {
            long start = System.nanoTime();
            String problem = null;
            try {
                action.run();
            } catch (Throwable t) { // also a missing class: the steps after this one do not depend on it
                problem = describe(t);
                Logger.error("The step \"" + name + "\" at the end of the run failed: " + problem);
            }
            steps.add(new Step(name, problem == null, (System.nanoTime() - start) / 1_000_000, problem));
        }

        /** Has to be the last call of a run. */
        public void finish() {
            write("finished", Instant.now());
        }

        /** With {@code /} on every system, so that a tool needs only one way to read it. */
        private static String place(Path path) {
            return path.toString().replace('\\', '/');
        }

        private void write(String state, Instant finishedAt) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schemaVersion", SCHEMA_VERSION);
            out.put("runId", RUN_ID);
            out.put("state", state);
            out.put("framework", ConfigContext.getEllithiumVersion());
            out.put("startedAt", startedAt == null ? null : startedAt.toString());
            out.put("finishedAt", finishedAt == null ? null : finishedAt.toString());
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("tests", tests.size());
            for (String status : new String[]{"passed", "failed", "skipped"}) {
                counts.put(status, tests.stream().filter(test -> test.status().equals(status)).count());
            }
            counts.put("retriedAttempts", retriedAttempts.get());
            counts.put("configurationFailures", configurationFailures.size());
            counts.put("heals", HEALS.get());
            out.put("counts", counts);
            out.put("tests", tests);
            out.put("configurationFailures", configurationFailures);
            out.put("suiteEndSteps", steps);
            Map<String, Object> reports = new LinkedHashMap<>();
            reports.put("allureResults", place(AllureEnvironmentManager.resolveAllureResultsDirectory().toPath()));
            reports.put("healingReport", HEALS.get() == 0 ? null
                    : place(Path.of(ConfigContext.getOutputFolder(), "Reports", "healing-report.json")));
            out.put("reports", reports);
            try {
                AtomicFiles.writeString(file, GSON.toJson(out));
            } catch (IOException | RuntimeException e) {
                Logger.error("The summary of the run could not be written to " + file + ": " + e.getMessage());
            }
        }
    }
}

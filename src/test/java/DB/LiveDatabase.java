package DB;

import org.testng.SkipException;

/**
 * The address of a real database server for the live tests, from an environment variable such as {@code ELLITHIUM_TEST_REDIS=localhost:6379}.
 * The pipeline starts the servers and sets all of them. Without the variable the test is skipped, so nobody needs a database to build Ellithium;
 * with {@code ELLITHIUM_TEST_DATABASES=required} a missing one is a failure, so the pipeline cannot skip a database unnoticed.
 * The value {@code none} switches one database off on purpose.
 */
record LiveDatabase(String host, int port) {

    /** User, password and database name of the throwaway test servers. */
    static final String USER = "ellithium", PASSWORD = "Local-test-1", DATABASE = "ellithium_test";

    static LiveDatabase of(String name) {
        String variable = "ELLITHIUM_TEST_" + name, value = System.getenv(variable);
        if (value == null || value.isBlank()) {
            if ("required".equalsIgnoreCase(System.getenv("ELLITHIUM_TEST_DATABASES"))) throw new IllegalStateException(variable + " is not set");
            throw new SkipException("No " + name + " server: " + variable + " is not set");
        }
        if (value.equalsIgnoreCase("none")) throw new SkipException("The " + name + " test is switched off");
        int colon = value.lastIndexOf(':');
        return new LiveDatabase(value.substring(0, colon), Integer.parseInt(value.substring(colon + 1)));
    }

    String portText() { return String.valueOf(port); }
}

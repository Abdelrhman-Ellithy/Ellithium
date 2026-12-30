package Ellithium.Utilities.helpers;

/**
 * Thrown when a file helper cannot open, read or write its file, so that a missing or broken test data file
 * fails the test instead of looking like an empty one.
 */
public class FileHelperException extends RuntimeException {

    public FileHelperException(String message) {
        super(message);
    }

    public FileHelperException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Wraps a failure. A failure that already is a {@code FileHelperException} is returned unchanged: it comes from
     * another helper method and names the file and the reason.
     */
    static FileHelperException of(String message, Exception cause) {
        if (cause instanceof FileHelperException known) {
            return known;
        }
        String reason = cause.getMessage();
        return new FileHelperException(reason == null || reason.isBlank() ? message : message + " (" + reason + ")", cause);
    }
}

package Ellithium.core.ai.internal;

/** Escaping for locator strings built from page text. <b>Internal:</b> not part of Ellithium's public API. */
public final class LocatorText {
    private LocatorText() {}

    /**
     * Text placed inside a UiAutomator string literal ({@code new UiSelector().text("...")}). The Android driver does not read it like
     * Java: only {@code \"} stands for a double quote, and every other backslash is taken as it is, so a backslash must not be doubled.
     */
    public static String uiAutomatorText(String text) {
        return text == null ? "" : text.replace("\"", "\\\"");
    }

    /** False for a text with a backslash at its end: the driver would take the closing quote as a part of the text. */
    public static boolean fitsUiAutomator(String text) {
        return text != null && !text.endsWith("\\");
    }
}

package Ellithium.core.ai.internal;

/** Escaping for locator strings built from page text. <b>Internal:</b> not part of Ellithium's public API. */
public final class LocatorText {
    private LocatorText() {}

    /**
     * Text placed inside a UiAutomator string literal ({@code new UiSelector().text("...")}): backslash and double quote escaped, so a
     * label containing them yields a valid selector instead of a broken one. Text without them is returned unchanged.
     */
    public static String uiAutomatorText(String text) {
        if (text == null) return "";
        if (text.indexOf('\\') < 0 && text.indexOf('"') < 0) return text;
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

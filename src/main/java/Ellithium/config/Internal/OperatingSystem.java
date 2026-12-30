package Ellithium.config.Internal;

import java.util.Locale;

/** The operating system that the tests run on. */
public final class OperatingSystem {

    public static final String NAME = System.getProperty("os.name", "");
    public static final String VERSION = System.getProperty("os.version", "");
    public static final boolean IS_WINDOWS = isWindows(NAME), IS_MAC = isMac(NAME), IS_LINUX = isLinux(NAME);

    private OperatingSystem() {}

    // "Darwin" contains "win", so only the start of the name is compared
    static boolean isWindows(String name) { return starts(name, "windows"); }
    static boolean isMac(String name) { return starts(name, "mac") || starts(name, "darwin"); }
    static boolean isLinux(String name) { return starts(name, "linux"); }

    private static boolean starts(String name, String prefix) { return name.toLowerCase(Locale.ROOT).startsWith(prefix); }
}

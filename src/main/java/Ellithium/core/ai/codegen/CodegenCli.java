package Ellithium.core.ai.codegen;

import Ellithium.Utilities.codegen.RecorderOptions;
import Ellithium.core.ai.config.AIConfigLoader;
import Ellithium.core.driver.DriverFactory;
import Ellithium.core.driver.HeadlessMode;
import Ellithium.core.driver.LocalDriverType;
import org.openqa.selenium.WebDriver;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class CodegenCli {

    private CodegenCli() {}

    private static final long SESSION_CAP_MS = 60L * 60L * 1000L;
    private static final long POLL_MS = 500L;

    public static void main(String[] args) {
        Map<String, String> flags = new HashMap<>();
        String url = parse(args, flags);
        if (url == null && flags.isEmpty()) {
            System.out.println("Usage: codegen [url] [--browser chrome|edge|firefox|safari] "
                    + "[--target test|pom] [--assert soft|hard] [--output <dir>] [--package <pkg>] "
                    + "[--class <ClassName>] [--save-storage <file>] [--load-storage <file>] [--headless] [--llm-polish]");
            System.out.println("(url is optional — omit it and type a URL in the browser after recording starts)");
            return;
        }

        boolean needsAi = flags.containsKey("llm-polish");
        if (needsAi) {
            AIConfigLoader.initialize();
        }

        LocalDriverType browser = browserOf(flags.getOrDefault("browser", "chrome"));
        HeadlessMode headless = flags.containsKey("headless") ? HeadlessMode.True : HeadlessMode.False;
        RecorderOptions opts = new RecorderOptions(
                sanitizeRelativePath("output", flags.getOrDefault("output", "src/test/java"), "src/test/java"),
                sanitizeRelativePath("package", flags.getOrDefault("package", "Pages"), "Pages"),
                browser.name(),
                flags.getOrDefault("target", "test"),
                flags.getOrDefault("assert", "soft"),
                flags.containsKey("llm-polish"),
                false);

        System.out.println("=== Ellithium Codegen — " + (url != null ? "recording " + url : "open a URL in the browser")
                + " in " + browser.getName() + " ===");
        System.out.println("Interact with the page; click 'Stop' in the overlay to generate code.");

        WebDriver driver = null;
        try {
            driver = DriverFactory.getNewLocalDriver(browser, headless);
            driver.get(url != null ? url : "about:blank");
            if (flags.containsKey("load-storage")) {
                if (url == null) {
                    System.out.println("[WARNING] --load-storage skipped: no URL was provided. "
                            + "Cookies and localStorage are domain-bound and cannot be applied on about:blank. "
                            + "Pass a starting URL so storage is loaded before recording begins.");
                } else {
                    StorageManager.load(driver, flags.get("load-storage"));
                }
            }
            InteractionRecorder.start(driver, opts, url);

            long deadline = System.currentTimeMillis() + SESSION_CAP_MS;
            boolean interrupted = false;
            while (InteractionRecorder.isRecording() && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(POLL_MS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); interrupted = true; break; }
            }
            if (!interrupted && InteractionRecorder.isRecording()) {
                System.out.println("Session cap reached (" + (SESSION_CAP_MS / 60_000) + " min) — stopping automatically.");
            }

            List<RecordedStep> steps = InteractionRecorder.stop();
            if (flags.containsKey("save-storage")) {
                StorageManager.save(driver, flags.get("save-storage"));
            }
            String startUrl = InteractionRecorder.getStartUrl();
            if (steps.isEmpty()) {
                System.out.println("No interactions recorded — nothing to generate.");
            } else {
                RecorderOptions effective = InteractionRecorder.getOptions();
                String className = flags.containsKey("class")
                        ? sanitizeClassName(flags.get("class"))
                        : deriveClassName(url != null ? url : startUrl);
                String path = effective.isTest()
                        ? PomCodeEmitter.emitTest(steps, className, effective, startUrl)
                        : PomCodeEmitter.emit(steps, className, effective);
                System.out.println(path != null
                        ? "Generated " + (effective.isTest() ? "test" : "POM") + " (" + effective.assertMode()
                        + " asserts): " + path + " (" + steps.size() + " steps)"
                        : "Code generation failed — see logs.");
            }
        } catch (Exception e) {
            System.out.println("Codegen session failed: " + e.getMessage());
        } finally {
            try { InteractionRecorder.stop(); } catch (Exception ignored) {}
            try { DriverFactory.quitDriver(); } catch (Exception ignored) {}
            if (needsAi) {
                try { Ellithium.core.ai.healing.EnsembleHealer.shutdown(); } catch (Exception ignored) {}
            }
        }
    }

    private static final java.util.Set<String> BOOLEAN_FLAGS = java.util.Set.of("headless", "llm-polish");

    private static String parse(String[] args, Map<String, String> flags) {
        String url = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("codegen")) continue;
            if (a.startsWith("--")) {
                String key = a.substring(2);
                if (BOOLEAN_FLAGS.contains(key)) {
                    flags.put(key, "true");
                } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    flags.put(key, args[++i]);
                } else {
                    System.out.println("Ignoring flag --" + key + ": expected a value (e.g. --" + key + " <value>)");
                }
            } else if (url == null) {
                url = a;
            }
        }
        return url;
    }

    /**
     * Rejects a {@code --output}/{@code --package} value containing a {@code ..} path segment —
     * both flags are concatenated raw into the generated file's write path by {@code PomCodeEmitter}
     * with no other validation, so an unsanitized value (typo or programmatically-constructed CI
     * input) could write generated Java source outside the intended project directory.
     */
    private static String sanitizeRelativePath(String flagName, String value, String fallback) {
        String normalized = value.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if (segment.equals("..")) {
                System.out.println("Ignoring --" + flagName + " \"" + value
                        + "\": '..' path segments are not allowed. Using default: " + fallback);
                return fallback;
            }
        }
        return value;
    }

    private static LocalDriverType browserOf(String name) {
        return switch (name.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "edge" -> LocalDriverType.Edge;
            case "firefox" -> LocalDriverType.FireFox;
            case "safari" -> LocalDriverType.Safari;
            default -> LocalDriverType.Chrome;
        };
    }

    static String sanitizeClassName(String name) {
        if (name == null || name.isBlank()) return "RecordedPage";
        String clean = name.replaceAll("[^a-zA-Z0-9]", "");
        if (clean.isEmpty()) return "RecordedPage";
        if (Character.isDigit(clean.charAt(0))) clean = "Page" + clean;
        return Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
    }

    static String deriveClassName(String url) {
        try {
            String path = new java.net.URI(url).getPath();
            String seg = (path == null || path.isBlank() || path.equals("/"))
                    ? new java.net.URI(url).getHost() : path;
            String[] parts = seg.replaceAll("[^a-zA-Z0-9]+", " ").trim().split("\\s+");
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (p.isEmpty()) continue;
                sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1).toLowerCase(java.util.Locale.ROOT));
            }
            String name = sb.toString();
            if (name.isEmpty()) name = "Recorded";
            if (Character.isDigit(name.charAt(0))) name = "Page" + name;
            return name + "Page";
        } catch (Exception e) {
            return "RecordedPage";
        }
    }
}

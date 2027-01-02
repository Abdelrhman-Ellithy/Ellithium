package Ellithium.core.ai;

import Ellithium.core.ai.internal.AtomicFiles;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Utility for programmatically modifying Java source files using AST parsing.
 * Essential for the AI self-healing mechanism to write fixed locators directly
 * back into the Page Object Model (POM) source code.
 *
 * <p>Thread-safe: uses per-file locking to prevent corruption during parallel execution.</p>
 *
 * <p>Supports two locator patterns:</p>
 * <ul>
 *   <li><b>Field-based:</b> {@code private final By loginBtn = By.id("old");}</li>
 *   <li><b>Inline:</b> {@code driver.click(By.id("old"));}</li>
 * </ul>
 *
 * <p>The inline strategy matches by <b>content</b> (the broken locator's value),
 * not by line number. This eliminates the line-shift bug that occurs when
 * JavaParser reformats the file on the first write.</p>
 */
public class JavaSourceModifier {

    // Per-file lock registry to prevent concurrent writes to the same POM file
    private static final ConcurrentHashMap<String, ReentrantLock> fileLocks = new ConcurrentHashMap<>();

    /**
     * Tracks files that have already passed the one-time git cleanliness check.
     * Once a file passes, subsequent patches to the same file skip the check —
     * the healer itself is the one that made those subsequent changes, so they
     * are safe to overwrite.
     */
    private static final ConcurrentHashMap<String, Boolean> gitCheckedFiles = new ConcurrentHashMap<>();

    private static ReentrantLock getFileLock(String filePath) {
        return fileLocks.computeIfAbsent(filePath, k -> new ReentrantLock());
    }

    /**
     * Runs one patch holding the per-file lock of this JVM and a cross-process lock (parallel forks patch the same
     * page objects); the patch parses the file inside both, so it always edits the latest content. The lock files
     * live under {@code Test-Output}, never beside the user's sources. If the cross-process lock cannot be taken
     * (read-only output folder), the patch runs as before with the per-JVM lock only.
     */
    private static boolean underFileLocks(String filePath, java.util.function.BooleanSupplier patch) {
        ReentrantLock lock = getFileLock(filePath);
        lock.lock();
        try {
            java.nio.file.Path lockFile;
            try {
                String key = Paths.get(filePath).toAbsolutePath().normalize().toString();
                lockFile = Paths.get(Ellithium.config.management.ConfigContext.DEFAULT_OUTPUT_FOLDER, "source-patch-locks",
                        Integer.toHexString(key.hashCode()) + "-" + Integer.toHexString(key.length()) + ".lock");
            } catch (Exception e) {
                return patch.getAsBoolean();
            }
            boolean[] result = new boolean[1];
            boolean[] ran = new boolean[1];
            try {
                AtomicFiles.withFileLock(lockFile, () -> {
                    ran[0] = true;
                    result[0] = patch.getAsBoolean();
                    return null;
                });
                return result[0];
            } catch (IOException e) {
                return ran[0] ? result[0] : patch.getAsBoolean();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Clears session state — call from {@code AISelfHealer#resetForSuite()} between suite runs. */
    public static void resetSessionState() {
        gitCheckedFiles.clear();
    }

    /**
     * Updates the value of a specific 'By' locator field in a given Java class file.
     * For example, it can change:
     * {@code private final By loginButton = By.id("old-id");}
     * into:
     * {@code private final By loginButton = By.cssSelector("#new-id");}
     *
     * <p>This method is thread-safe. Concurrent calls targeting the same file
     * will be serialized via per-file locking.</p>
     *
     * @param filePath    Absolute path to the .java file
     * @param fieldName   The variable name of the locator (e.g., "loginButton")
     * @param newByString The new By declaration as a string (e.g., "By.cssSelector(\"#new-id\")")
     * @return true if successfully modified and saved, false otherwise
     */
    public static boolean updateLocatorValue(String filePath, String fieldName, String newByString) {
        return underFileLocks(filePath, () -> updateLocatorValueLocked(filePath, fieldName, newByString));
    }

    private static boolean updateLocatorValueLocked(String filePath, String fieldName, String newByString) {
        try {
            File javaFile = new File(filePath);
            if (!javaFile.exists()) {
                Reporter.log("Java file not found for AST modification: " + filePath, LogLevel.ERROR);
                return false;
            }
            if (!prepareForPatch(javaFile)) return false;
            String patched = patchedField(Files.readString(javaFile.toPath()), fieldName, newByString);
            if (patched == null) {
                Reporter.log("Could not find locator field '" + fieldName + "' in file: " + filePath, LogLevel.ERROR);
                return false;
            }
            AtomicFiles.writeString(Paths.get(filePath), patched);
            Reporter.log("Successfully healed locator '" + fieldName + "' in file: " + filePath, LogLevel.INFO_GREEN);
            return true;
        } catch (IOException e) {
            Reporter.log("Failed to write updated AST to file: " + filePath, LogLevel.ERROR);
            return false;
        } catch (Exception e) {
            Reporter.log("AST parsing error: " + e.getMessage(), LogLevel.ERROR);
            return false;
        }
    }

    /**
     * Updates a locator by matching its OLD value content in the AST, regardless of line number.
     *
     * <p>This is the primary method for healing inline locators like:
     * {@code driverActions.elements().sendData(By.id("test"), username);}
     * It finds the By.xxx("test") call anywhere in the file by matching the By method name
     * and argument value, then replaces it with the new expression.</p>
     *
     * @param filePath       Path to the .java file
     * @param oldByMethod    The By method name (e.g., "id", "cssSelector", "tagName", "xpath")
     * @param oldByValue     The old locator value string (e.g., "test", "lpl", "bt")
     * @param newByString    The new By declaration as a string (e.g., "By.id(\"username\")")
     * @return true if successfully modified and saved, false otherwise
     */
    public static boolean updateLocatorByOldValue(String filePath, String oldByMethod, String oldByValue, String newByString) {
        return underFileLocks(filePath, () -> updateLocatorByOldValueLocked(filePath, oldByMethod, oldByValue, newByString));
    }

    private static boolean updateLocatorByOldValueLocked(String filePath, String oldByMethod, String oldByValue, String newByString) {
        try {
            File javaFile = new File(filePath);
            if (!javaFile.exists()) {
                Reporter.log("Java file not found for AST modification: " + filePath, LogLevel.ERROR);
                return false;
            }
            if (!prepareForPatch(javaFile)) return false;
            InlinePatch r = patchedInline(Files.readString(javaFile.toPath()), oldByMethod, oldByValue, newByString);
            String oldPattern = "By." + oldByMethod + "(\"" + oldByValue + "\")";
            if (r.content() == null) {
                if (r.ambiguousText()) {
                    Reporter.log("Text fallback skipped: multiple occurrences of " + oldPattern
                            + " found in " + filePath
                            + " — cannot safely replace without corrupting other usages", LogLevel.WARN);
                } else {
                    Reporter.log("Could not find inline locator By." + oldByMethod + "(\"" + oldByValue
                            + "\") in file (AST + text fallback both failed): " + filePath, LogLevel.ERROR);
                }
                return false;
            }
            AtomicFiles.writeString(Paths.get(filePath), r.content());
            if (r.textFallback()) {
                Reporter.log("Successfully healed inline locator (text fallback) " + oldPattern
                        + " → " + newByString + " in file: " + filePath, LogLevel.INFO_GREEN);
            } else {
                Reporter.log("Successfully healed " + r.replaced() + " inline locator(s) By." + oldByMethod
                        + "(\"" + oldByValue + "\") → " + newByString + " in file: " + filePath, LogLevel.INFO_GREEN);
            }
            return true;
        } catch (IOException e) {
            Reporter.log("Failed to write updated AST to file: " + filePath, LogLevel.ERROR);
            return false;
        } catch (Exception e) {
            Reporter.log("AST parsing error: " + e.getMessage(), LogLevel.ERROR);
            return false;
        }
    }

    /**
     * The content {@code filePath} would have after the patch, computed exactly as the patch would write it but without writing
     * anything (no git check, no lock): used to show a reviewable diff. {@code fieldName} selects the field form, otherwise the
     * inline form by the old {@code By} method and value; null when the patch does not apply.
     */
    public static String previewPatch(String filePath, String fieldName, String oldByMethod, String oldByValue, String newByString) {
        try {
            String content = Files.readString(Paths.get(filePath));
            if (fieldName != null) return patchedField(content, fieldName, newByString);
            if (oldByMethod != null) return patchedInline(content, oldByMethod, oldByValue, newByString).content();
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Parses with lexical preservation, so printing keeps every untouched character of the user's file. */
    private static CompilationUnit parsePreserving(String content) {
        CompilationUnit cu = StaticJavaParser.parse(content);
        try {
            com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter.setup(cu);
        } catch (RuntimeException e) {
            return StaticJavaParser.parse(content);   // construct the preserving printer cannot handle: plain AST, printed as before
        }
        return cu;
    }

    private static String print(CompilationUnit cu) {
        try {
            return com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter.print(cu);
        } catch (RuntimeException e) {
            return cu.toString();
        }
    }

    /** The content with the {@code By} / {@code AppiumBy} field {@code fieldName} initialised to {@code newByString}; null if absent. */
    static String patchedField(String content, String fieldName, String newByString) {
        CompilationUnit cu = parsePreserving(content);
        Optional<VariableDeclarator> fieldOpt = cu.findAll(VariableDeclarator.class).stream()
                .filter(v -> v.getNameAsString().equals(fieldName))
                .filter(v -> {
                    String t = v.getType().asString();
                    return t.equals("By") || t.equals("AppiumBy");
                })
                .findFirst();
        if (fieldOpt.isEmpty()) return null;
        fieldOpt.get().setInitializer(StaticJavaParser.parseExpression(newByString));
        if (newByString.startsWith("AppiumBy.")) cu.addImport("io.appium.java_client.AppiumBy");
        return print(cu);
    }

    /** Result of an inline patch: the new content (null = not applied), how many calls were replaced, and how. */
    record InlinePatch(String content, int replaced, boolean textFallback, boolean ambiguousText) {}

    /**
     * Every {@code By.<method>("<value>")} / {@code AppiumBy...} call in the file replaced by {@code newByString}. When the AST finds
     * none (e.g. a file JavaParser re-printed earlier), a plain text replacement is used, but only for exactly one occurrence.
     */
    static InlinePatch patchedInline(String content, String oldByMethod, String oldByValue, String newByString) {
        CompilationUnit cu = parsePreserving(content);
        List<MethodCallExpr> targets = new java.util.ArrayList<>();
        for (MethodCallExpr call : cu.findAll(MethodCallExpr.class)) {
            if (call.getScope().isEmpty()) continue;
            String scopeName = call.getScope().get().toString();
            if (!scopeName.equals("By") && !scopeName.equals("AppiumBy")) continue;
            if (!call.getNameAsString().equals(oldByMethod)) continue;
            if (call.getArguments().isEmpty()) {
                if (oldByValue == null || oldByValue.isEmpty()) targets.add(call);
                continue;
            }
            Expression arg = call.getArgument(0);
            if (arg instanceof StringLiteralExpr literal && literal.getValue().equals(oldByValue)) targets.add(call);
        }
        if (!targets.isEmpty()) {
            for (MethodCallExpr targetCall : targets) targetCall.replace(StaticJavaParser.parseExpression(newByString));
            if (newByString.startsWith("AppiumBy.")) cu.addImport("io.appium.java_client.AppiumBy");
            return new InlinePatch(print(cu), targets.size(), false, false);
        }
        String oldPattern = "By." + oldByMethod + "(\"" + oldByValue + "\")";
        int firstIdx = content.indexOf(oldPattern);
        if (firstIdx < 0) return new InlinePatch(null, 0, false, false);
        if (content.indexOf(oldPattern, firstIdx + 1) >= 0) return new InlinePatch(null, 0, false, true);
        return new InlinePatch(content.replace(oldPattern, newByString), 1, true, false);
    }

    /** Longest wait for "git status" before a patch is skipped. */
    static final long GIT_STATUS_TIMEOUT_SECONDS = 10;

    private static boolean prepareForPatch(File javaFile) {
        String path = javaFile.getAbsolutePath();

        // Run the git cleanliness check exactly once per file per session.
        // If the file was already checked (and cleared) in this session it means
        // the healer itself wrote those changes — safe to continue patching.
        if (gitCheckedFiles.putIfAbsent(path, Boolean.TRUE) == null) {
            try {
                ProcessBuilder pb = new ProcessBuilder("git", "status", "--porcelain", path);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                // bounded: a slow or stuck git (index lock, huge repository) must not hold the suite-end patch step
                java.util.concurrent.CompletableFuture<String> output = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try {
                        return new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
                    } catch (IOException e) {
                        return "";
                    }
                }, task -> Thread.ofVirtual().start(task));
                if (!proc.waitFor(GIT_STATUS_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    gitCheckedFiles.remove(path);
                    Reporter.log("AI source-patch skipped: git status did not answer within " + GIT_STATUS_TIMEOUT_SECONDS + " s — " + path,
                            LogLevel.WARN);
                    return false;
                }
                String out = output.get(GIT_STATUS_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                if (!out.isEmpty()) {
                    // File is dirty from external changes — remove from checked set
                    // so the check runs again if the file is patched in a future suite.
                    gitCheckedFiles.remove(path);
                    Reporter.log("AI source-patch aborted: file has uncommitted changes — " + path, LogLevel.WARN);
                    return false;
                }
            } catch (Exception e) {
                Reporter.log("AI source-patch: git check skipped (" + e.getMessage() + "), proceeding without guard", LogLevel.DEBUG);
            }
        }
        return true;
    }
}

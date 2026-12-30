package Ellithium.core.ai.healing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One reusable copy of ONNX Runtime's native libraries on Windows.
 *
 * <p>By default onnxruntime-java copies its DLLs (~17 MB) into a new {@code %TEMP%\onnxruntime-java*} directory in every JVM and asks the
 * JVM to delete it at exit; Windows cannot delete a DLL that is still loaded, so every test run leaks one directory. Before the first
 * ONNX Runtime class initialises, this extracts the libraries once per library version into
 * {@code %TEMP%\ellithium-native\onnxruntime-<os-arch>-<sha256>}, verifies the bytes against the jar on every use, and points
 * {@code onnxruntime.native.path} at it, so every later JVM reuses the same files. It also removes directories leaked by earlier runs
 * (older than {@link #STALE_HOURS} hours, containing only ONNX Runtime libraries; files still in use are locked by Windows and skipped).
 *
 * <p>Windows only: elsewhere ONNX Runtime already deletes its copy after loading it, and a shared {@code /tmp} must not hold a reusable
 * library. A user-set {@code onnxruntime.native.path} is always respected. Never throws: on any problem ONNX Runtime keeps its default
 * loading.
 */
final class OrtNativeCache {
    private OrtNativeCache() {}

    private static final String PROP = "onnxruntime.native.path";
    private static final String[] LIBS = {"onnxruntime_providers_shared", "onnxruntime", "onnxruntime4j_jni"};
    private static final Set<String> ORT_FILES = Set.of("onnxruntime.dll", "onnxruntime4j_jni.dll", "onnxruntime_providers_shared.dll",
            "onnxruntime.pdb", "onnxruntime4j_jni.pdb");
    static final int STALE_HOURS = 6;
    private static boolean done;

    static synchronized void prepare() {
        if (done) return;
        done = true;
        try {
            if (!isWindows() || System.getProperty(PROP) != null) return;
            String osArch = osArch();
            if (osArch == null) return;
            ClassLoader cl = Class.forName("ai.onnxruntime.OrtEnvironment", false, OrtNativeCache.class.getClassLoader()).getClassLoader();
            Map<String, byte[]> files = new LinkedHashMap<>();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String lib : LIBS) {
                String name = lib + ".dll";
                try (InputStream in = cl.getResourceAsStream("ai/onnxruntime/native/" + osArch + "/" + name)) {
                    if (in == null) continue;
                    byte[] b = in.readAllBytes();
                    files.put(name, b);
                    md.update(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    md.update(b);
                }
            }
            if (!files.containsKey("onnxruntime.dll") || !files.containsKey("onnxruntime4j_jni.dll")) return;
            Path root = root();
            Path dir = root.resolve("onnxruntime-" + osArch + "-" + HexFormat.of().formatHex(md.digest()).substring(0, 16));
            if (!matches(dir, files)) {
                Files.createDirectories(root);
                Path staging = Files.createTempDirectory(root, "staging-");
                try {
                    for (Map.Entry<String, byte[]> e : files.entrySet()) Files.write(staging.resolve(e.getKey()), e.getValue());
                    try {
                        Files.move(staging, dir, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException raceOrExisting) {
                        // another JVM published the same version first (or a stale, mismatching copy is in use): keep theirs if it matches
                    }
                } finally {
                    deleteTree(staging);
                }
                if (!matches(dir, files)) return;
            }
            System.setProperty(PROP, dir.toAbsolutePath().toString());
            sweep(root, dir);
        } catch (Throwable ignored) {
            // ONNX Runtime keeps its default extraction
        }
    }

    /** {@code %TEMP%\ellithium-native}: per-user on Windows. */
    static Path root() { return Paths.get(System.getProperty("java.io.tmpdir"), "ellithium-native"); }

    static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }

    private static String osArch() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (arch.equals("amd64") || arch.equals("x86_64")) return "win-x64";
        if (arch.equals("aarch64") || arch.equals("arm64")) return "win-aarch64";
        return null;
    }

    /** Every library present with exactly the jar's bytes. */
    private static boolean matches(Path dir, Map<String, byte[]> files) {
        try {
            if (!Files.isDirectory(dir)) return false;
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                Path p = dir.resolve(e.getKey());
                if (!Files.isRegularFile(p) || Files.size(p) != e.getValue().length || !Arrays.equals(Files.readAllBytes(p), e.getValue())) return false;
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Removes other ONNX Runtime versions' caches and staging leftovers here, and directories leaked into %TEMP% by earlier runs. */
    private static void sweep(Path root, Path keep) {
        long cutoff = System.currentTimeMillis() - STALE_HOURS * 3_600_000L;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (p.equals(keep) || !Files.isDirectory(p) || !(n.startsWith("onnxruntime-") || n.startsWith("staging-"))) continue;
                if (Files.getLastModifiedTime(p).toMillis() < cutoff) deleteTree(p);
            }
        } catch (Exception ignored) {}
        Path tmp = root.getParent();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(tmp, "onnxruntime-java*")) {
            for (Path p : ds) {
                if (!Files.isDirectory(p) || Files.getLastModifiedTime(p).toMillis() >= cutoff || !onlyOrtFiles(p)) continue;
                deleteTree(p);
            }
        } catch (Exception ignored) {}
    }

    private static boolean onlyOrtFiles(Path dir) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) if (!Files.isRegularFile(p) || !ORT_FILES.contains(p.getFileName().toString().toLowerCase(Locale.ROOT))) return false;
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Best-effort recursive delete; files still loaded by a running process are locked by Windows and stay. */
    static void deleteTree(Path p) {
        try {
            if (Files.isDirectory(p)) {
                try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                    for (Path c : ds) deleteTree(c);
                }
            }
            Files.deleteIfExists(p);
        } catch (Exception ignored) {}
    }
}

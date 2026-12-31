package Ellithium.core.ai.crypto;

import Ellithium.core.logging.LogLevel;
import Ellithium.core.reporting.Reporter;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

public class ModelDecryptor {

    static final String  MODEL_RESOURCE_PATH     = "/Ellithium-ai-model/model_quantized.onnx.enc";
    private static final String TOKENIZER_RESOURCE_PATH = "/Ellithium-ai-model/tokenizer.json";
    private static final String NATIVE_BASE_NAME        = "ellcrypto";

    private static volatile boolean nativeLoaded    = false;
    private static volatile boolean nativeAttempted = false;

    private static native byte[] nativeDecrypt(byte[] enc);

    public static byte[] decryptModel() {
        if (!ensureNativeLoaded()) {
            Reporter.log("[TIER 2] ModelDecryptor: native crypto library unavailable", LogLevel.WARN);
            return null;
        }
        byte[] encrypted = loadResource(MODEL_RESOURCE_PATH);
        if (encrypted == null) {
            Reporter.log("[TIER 2] ModelDecryptor: encrypted model not found", LogLevel.DEBUG);
            return null;
        }
        try {
            byte[] plaintext = nativeDecrypt(encrypted);
            if (plaintext == null || plaintext.length == 0) {
                Reporter.log("[TIER 2] ModelDecryptor: native decrypt returned no data", LogLevel.ERROR);
                return null;
            }
            return plaintext;
        } catch (Throwable t) {
            Reporter.log("[TIER 2] ModelDecryptor: native decrypt failed: " + t.getMessage(), LogLevel.ERROR);
            return null;
        }
    }

    /**
     * Reads an encrypted classpath file and decrypts it in memory.
     *
     * @throws IllegalStateException if the file is missing or cannot be decrypted
     */
    public static byte[] decryptResource(String path) {
        byte[] encrypted = loadResource(path);
        if (encrypted == null) throw new IllegalStateException("missing classpath resource " + path);
        if (!ensureNativeLoaded()) throw new IllegalStateException("native crypto library unavailable");
        byte[] plaintext = nativeDecrypt(encrypted);
        if (plaintext == null || plaintext.length == 0) throw new IllegalStateException("cannot decrypt " + path);
        return plaintext;
    }

    public static byte[] loadTokenizer() {
        return loadResource(TOKENIZER_RESOURCE_PATH);
    }

    public static boolean isModelResourcePresent() {
        try (java.io.InputStream is = ModelDecryptor.class.getResourceAsStream(MODEL_RESOURCE_PATH)) {
            return is != null;
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    private static synchronized boolean ensureNativeLoaded() {
        if (nativeLoaded)    return true;
        if (nativeAttempted) return false;
        nativeAttempted = true;

        String resourcePath = nativeResourcePath();
        if (resourcePath == null) {
            Reporter.log("[TIER 2] ModelDecryptor: unsupported platform — "
                    + System.getProperty("os.name") + " / " + System.getProperty("os.arch"), LogLevel.WARN);
            return false;
        }

        byte[] libBytes = loadResource(resourcePath);
        if (libBytes == null) {
            Reporter.log("[TIER 2] ModelDecryptor: native library not found: " + resourcePath, LogLevel.WARN);
            return false;
        }
        try {
            String suffix = resourcePath.substring(resourcePath.lastIndexOf('.'));
            if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
                // Windows cannot delete a loaded DLL, so a per-JVM temp copy leaks: reuse ONE verified copy per library version instead
                try {
                    java.nio.file.Path cached = windowsCachedLibrary(libBytes, suffix);
                    if (cached != null) return loadLibraryFile(cached.toFile());
                } finally {
                    java.util.Arrays.fill(libBytes, (byte) 0);
                }
                return false;
            }
            java.nio.file.Path tmp = createSecureTempFile(suffix);
            Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("ell-native-cleanup").unstarted(() -> {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
            }));
            try {
                Files.write(tmp, libBytes);
                boolean loaded = loadLibraryFile(tmp.toFile());
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
                return loaded;
            } finally {
                java.util.Arrays.fill(libBytes, (byte) 0);
            }
        } catch (IOException e) {
            Reporter.log("[TIER 2] ModelDecryptor: failed to write temp native library: " + e.getMessage(), LogLevel.WARN);
            return false;
        }
    }

    /**
     * {@code %TEMP%\ellithium-native\ellcrypto-<sha256>.dll}: written once (owner-only staging file, atomic move), byte-verified against the
     * jar before every load, reused by every later JVM. Also removes copies leaked by earlier versions (older than 6 hours; a copy still
     * loaded by a running JVM is locked by Windows and stays). Returns null when no verified copy can be produced.
     */
    private static java.nio.file.Path windowsCachedLibrary(byte[] libBytes, String suffix) {
        try {
            String key = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(libBytes)).substring(0, 16);
            java.nio.file.Path root = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "ellithium-native");
            java.nio.file.Path lib = root.resolve(NATIVE_BASE_NAME + "-" + key + suffix);
            if (!sameBytes(lib, libBytes)) {
                Files.createDirectories(root);
                java.nio.file.Path staging = createSecureTempFile(suffix);
                try {
                    Files.write(staging, libBytes);
                    try {
                        Files.move(staging, lib, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException raceOrInUse) {
                        // another JVM published it first, or a mismatching copy is loaded elsewhere: verified below
                    }
                } finally {
                    try { Files.deleteIfExists(staging); } catch (Exception ignored) {}
                }
                if (!sameBytes(lib, libBytes)) return null;
            }
            sweepLeakedCopies(root, lib, suffix);
            return lib;
        } catch (Exception e) {
            Reporter.log("[TIER 2] ModelDecryptor: native library cache unavailable: " + e.getClass().getSimpleName(), LogLevel.DEBUG);
            return null;
        }
    }

    private static boolean sameBytes(java.nio.file.Path p, byte[] expected) {
        try {
            return Files.isRegularFile(p) && Files.size(p) == expected.length && java.util.Arrays.equals(Files.readAllBytes(p), expected);
        } catch (IOException e) {
            return false;
        }
    }

    private static void sweepLeakedCopies(java.nio.file.Path root, java.nio.file.Path keep, String suffix) {
        long cutoff = System.currentTimeMillis() - 6 * 3_600_000L;
        for (java.nio.file.Path dir : new java.nio.file.Path[]{root.getParent(), root}) {
            try (java.nio.file.DirectoryStream<java.nio.file.Path> ds = Files.newDirectoryStream(dir, NATIVE_BASE_NAME + "*" + suffix)) {
                for (java.nio.file.Path p : ds) {
                    if (p.equals(keep) || !Files.isRegularFile(p) || Files.getLastModifiedTime(p).toMillis() >= cutoff) continue;
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }
    }

    private static java.nio.file.Path createSecureTempFile(String suffix) throws IOException {
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            java.nio.file.attribute.FileAttribute<java.util.Set<java.nio.file.attribute.PosixFilePermission>> ownerOnly =
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.util.EnumSet.of(
                            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
            return Files.createTempFile(NATIVE_BASE_NAME, suffix, ownerOnly);
        }
        java.nio.file.Path tmp = Files.createTempFile(NATIVE_BASE_NAME, suffix);
        try {
            java.nio.file.attribute.AclFileAttributeView acl =
                    Files.getFileAttributeView(tmp, java.nio.file.attribute.AclFileAttributeView.class);
            if (acl != null) {
                java.nio.file.attribute.UserPrincipal owner = acl.getOwner();
                java.nio.file.attribute.AclEntry ownerOnly = java.nio.file.attribute.AclEntry.newBuilder()
                        .setType(java.nio.file.attribute.AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(java.util.EnumSet.allOf(java.nio.file.attribute.AclEntryPermission.class))
                        .build();
                acl.setAcl(java.util.List.of(ownerOnly));
            }
        } catch (Exception ignored) {}
        return tmp;
    }

    private static boolean loadLibraryFile(File libFile) {
        try {
            System.load(libFile.getAbsolutePath());
            nativeLoaded = true;
            Reporter.log("[TIER 2] ModelDecryptor: native library loaded", LogLevel.DEBUG);
            return true;
        } catch (Throwable t) {
            Reporter.log("[TIER 2] ModelDecryptor: System.load failed: " + t.getMessage(), LogLevel.WARN);
            return false;
        }
    }

    private static String nativeResourcePath() {
        String os   = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);

        String osTag, ext;
        if      (os.contains("win"))                           { osTag = "windows"; ext = "dll";   }
        else if (os.contains("mac") || os.contains("darwin")) { osTag = "macos";   ext = "dylib"; }
        else if (os.contains("nux") || os.contains("nix"))    { osTag = "linux";   ext = "so";    }
        else return null;

        String archTag;
        if      (arch.contains("aarch64") || arch.contains("arm64"))                              archTag = "arm64";
        else if (arch.contains("amd64")   || arch.contains("x86_64") || arch.contains("x64"))    archTag = "x64";
        else return null;

        return "/native/" + NATIVE_BASE_NAME + "-" + osTag + "-" + archTag + "." + ext;
    }

    private static byte[] loadResource(String path) {
        try (InputStream is = ModelDecryptor.class.getResourceAsStream(path)) {
            if (is == null) return null;
            return readAllBytes(is);
        } catch (IOException e) {
            Reporter.log("[TIER 2] ModelDecryptor: classpath read failed for " + path + ": " + e.getMessage(), LogLevel.WARN);
            return null;
        }
    }

    private static byte[] readAllBytes(InputStream is) throws IOException {
        // same bytes; avoids the growing 8 KB-chunk buffer and its final copy (~100 MB peak for the ~35 MB model)
        return is.readAllBytes();
    }
}

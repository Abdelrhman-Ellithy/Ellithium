package Ellithium.core.ai.internal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Crash-safe file replacement shared by every store that rewrites a whole file (baselines JSON mirror, telemetry, hard negatives,
 * traceability, source-patch proposals, patched user source, generated page objects and features). <b>Internal:</b> not public API.
 * A reader or a crash never sees a half-written file: the new content goes to a temporary file in the target's own
 * directory (same file system, so the rename can be atomic) and then replaces the target in one move.
 */
public final class AtomicFiles {
    private static final int ACCESS_DENIED_RETRIES = 5;
    private static final long ACCESS_DENIED_BACKOFF_MS = 40;

    private AtomicFiles() {}

    /** Replaces {@code target} with {@code content} (UTF-8) atomically where the file system allows it. */
    public static void writeString(Path target, String content) throws IOException {
        Path abs = target.toAbsolutePath();
        Path dir = abs.getParent();
        if (dir != null) Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir != null ? dir : Path.of("."), abs.getFileName().toString(), ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            move(tmp, abs);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void move(Path tmp, Path target) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException e) {
                // Windows: a virus scanner, indexer or IDE briefly holding the target denies the replace; retry shortly
                if (attempt >= ACCESS_DENIED_RETRIES) throw e;
                try {
                    Thread.sleep(ACCESS_DENIED_BACKOFF_MS * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Body that runs while this process holds the cross-process lock. */
    public interface LockedBody<T> {
        T run() throws IOException;
    }

    /**
     * Runs {@code body} holding an exclusive lock on {@code lockFile}, so processes (parallel forks) that
     * read-modify-write the same file take turns. Threads of one JVM must still synchronise among themselves:
     * a JVM may hold only one lock per file.
     */
    public static <T> T withFileLock(Path lockFile, LockedBody<T> body) throws IOException {
        Path lockPath = lockFile.toAbsolutePath();
        Path dir = lockPath.getParent();
        if (dir != null) Files.createDirectories(dir);
        try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            return body.run();
        }
    }
}

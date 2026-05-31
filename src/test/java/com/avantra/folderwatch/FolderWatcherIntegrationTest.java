package com.avantra.folderwatch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests against the real Windows kernel: a temp tree is watched, files are touched, and
 * the resulting events are asserted. Recursion is verified by creating files in a freshly-made
 * subdirectory after the watch is established.
 */
@EnabledOnOs(OS.WINDOWS)
class FolderWatcherIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static boolean waitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    @Test
    @Timeout(30)
    void detectsFileCreatedInNewSubdirectoryRecursively(@TempDir Path dir) throws Exception {
        try (FolderWatcher watcher = FolderWatcher.create()) {
            watcher.watch(dir, Filter.defaults());

            // Subdirectory created AFTER the watch starts -> exercises bWatchSubtree.
            Path sub = dir.resolve("camera");
            Files.createDirectories(sub);
            Path file = sub.resolve("DSC0001.arw");
            Files.writeString(file, "raw-bytes");

            List<FileEvent> seen = new CopyOnWriteArrayList<>();
            boolean found = waitUntil(() -> {
                try {
                    FileEvent e = watcher.poll(200, TimeUnit.MILLISECONDS);
                    if (e != null) {
                        seen.add(e);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return seen.stream().anyMatch(e -> e.relativePath() != null
                        && e.relativePath().getFileName().equals(Path.of("DSC0001.arw")));
            });

            assertTrue(found, () -> "expected an event for DSC0001.arw, saw: " + seen);
        }
    }

    @Test
    @Timeout(30)
    void stableWatcherEmitsReadyForClosedFile(@TempDir Path dir) throws Exception {
        List<StableEvent> stable = new CopyOnWriteArrayList<>();
        try (FolderWatcher watcher = FolderWatcher.create();
             StableFileWatcher stableWatcher = StableFileWatcher.builder(stable::add)
                     .quietPeriod(Duration.ofMillis(300))
                     .build()) {

            stableWatcher.attachTo(watcher);
            watcher.watch(dir, Filter.defaults());

            Path file = dir.resolve("photo.jpg");
            Files.writeString(file, "jpeg-bytes"); // written and closed immediately

            boolean ready = waitUntil(() -> stable.stream()
                    .anyMatch(e -> e.kind() == StableEvent.Kind.READY
                            && e.relativePath() != null
                            && e.relativePath().getFileName().equals(Path.of("photo.jpg"))));

            assertTrue(ready, () -> "expected READY for photo.jpg, saw: " + stable);
        }
    }

    @Test
    @Timeout(30)
    void stableWatcherEmitsRenamedForInTreeRename(@TempDir Path dir) throws Exception {
        // Create the source before watching so only the rename (not a CREATE+settle) is observed.
        Path src = dir.resolve("DSC0002.tmp");
        Files.writeString(src, "raw-bytes");

        List<StableEvent> stable = new CopyOnWriteArrayList<>();
        try (FolderWatcher watcher = FolderWatcher.create();
             StableFileWatcher stableWatcher = StableFileWatcher.builder(stable::add)
                     .quietPeriod(Duration.ofMillis(300))
                     .build()) {

            stableWatcher.attachTo(watcher);
            watcher.watch(dir, Filter.defaults());

            Path dst = dir.resolve("DSC0002.arw");
            Files.move(src, dst);

            boolean renamed = waitUntil(() -> stable.stream().anyMatch(e ->
                    e.kind() == StableEvent.Kind.RENAMED
                            && e.relativePath() != null
                            && e.relativePath().getFileName().equals(Path.of("DSC0002.arw"))
                            && e.oldRelativePath() != null
                            && e.oldRelativePath().getFileName().equals(Path.of("DSC0002.tmp"))));

            assertTrue(renamed, () -> "expected RENAMED tmp->arw, saw: " + stable);
        }
    }

    @Test
    @Timeout(30)
    void reportsDeletion(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("temp.dat");
        Files.writeString(file, "x");

        try (FolderWatcher watcher = FolderWatcher.create()) {
            watcher.watch(dir, Filter.defaults());
            Files.delete(file);

            List<FileEvent> seen = new CopyOnWriteArrayList<>();
            boolean sawDelete = waitUntil(() -> {
                try {
                    FileEvent e = watcher.poll(200, TimeUnit.MILLISECONDS);
                    if (e != null) {
                        seen.add(e);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                return seen.stream().anyMatch(e -> e.kind() == EventKind.DELETED
                        && e.relativePath() != null
                        && e.relativePath().getFileName().equals(Path.of("temp.dat")));
            });

            assertTrue(sawDelete, () -> "expected DELETED for temp.dat, saw: " + seen);
        }
    }
}

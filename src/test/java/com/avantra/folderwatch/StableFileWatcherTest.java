package com.avantra.folderwatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link StableFileWatcher}'s state machine with virtual time ({@link ManualScheduler}) and a
 * scripted {@link StabilityProbe}, so debounce/probe/backoff behaviour is asserted deterministically
 * with zero real waiting.
 */
class StableFileWatcherTest {

    private static final Path ROOT = Path.of("C:\\watch");
    private static final Duration QUIET = Duration.ofSeconds(2);

    private ManualScheduler clock;
    private ScriptedProbe probe;
    private List<StableEvent> events;
    private StableFileWatcher watcher;
    private long seq;

    /** A probe returning a scripted sequence of results, then a fallback. Records what it probed. */
    private static final class ScriptedProbe implements StabilityProbe {
        final Deque<Result> script = new ArrayDeque<>();
        final List<Path> probed = new ArrayList<>();
        Result fallback = Result.READY;

        @Override
        public Result probe(Path absolutePath) {
            probed.add(absolutePath);
            return script.isEmpty() ? fallback : script.poll();
        }
    }

    @BeforeEach
    void setUp() {
        clock = new ManualScheduler();
        probe = new ScriptedProbe();
        events = new ArrayList<>();
        watcher = StableFileWatcher.builder(events::add)
                .quietPeriod(QUIET)
                .backoff(List.of(Duration.ofMillis(500), Duration.ofSeconds(1)))
                .scheduler(clock)
                .probe(probe)
                .build();
        seq = 0;
    }

    private FileEvent event(EventKind kind, String rel, String oldRel) {
        return new FileEvent(1, ROOT,
                rel == null ? null : Path.of(rel),
                oldRel == null ? null : Path.of(oldRel),
                kind, seq++);
    }

    @Test
    void quietPeriodResetsOnEachWriteThenEmitsOneReady() {
        watcher.accept(event(EventKind.CREATED, "DSC1.arw", null));
        clock.advance(Duration.ofSeconds(1));
        assertTrue(events.isEmpty(), "must not emit before the quiet period elapses");

        watcher.accept(event(EventKind.MODIFIED, "DSC1.arw", null)); // resets the timer
        clock.advance(Duration.ofSeconds(1));
        assertTrue(events.isEmpty(), "a write within the quiet period must restart the wait");

        clock.advance(Duration.ofSeconds(1)); // now 2s since the last write
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
        assertEquals(Path.of("DSC1.arw"), events.get(0).relativePath());

        clock.advance(Duration.ofSeconds(10));
        assertEquals(1, events.size(), "no duplicate READY after settling");
    }

    @Test
    void busyProbeRetriesWithBackoffUntilReady() {
        probe.script.add(StabilityProbe.Result.BUSY); // first probe: writer still holds it
        // subsequent probes fall through to READY

        watcher.accept(event(EventKind.CREATED, "clip.mov", null));
        clock.advance(QUIET); // first probe fires -> BUSY -> reschedule at backoff[0] = 500ms
        assertTrue(events.isEmpty(), "BUSY must not emit");

        clock.advance(Duration.ofMillis(500)); // retry -> READY
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
        assertEquals(2, probe.probed.size(), "should have probed exactly twice");
    }

    @Test
    void deleteCancelsPendingSettleAndEmitsDeleted() {
        watcher.accept(event(EventKind.CREATED, "DSC2.arw", null));
        clock.advance(Duration.ofSeconds(1)); // timer pending, not yet due

        watcher.accept(event(EventKind.DELETED, "DSC2.arw", null));
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.DELETED, events.get(0).kind());

        clock.advance(Duration.ofSeconds(10));
        assertEquals(1, events.size(), "a cancelled settle must never emit READY");
        assertTrue(probe.probed.isEmpty(), "deleted file must never be probed");
    }

    @Test
    void inTreeRenameEmitsSingleRenamedEventAfterSettle() {
        watcher.accept(event(EventKind.RENAMED, "export.arw", "export.tmp"));
        assertTrue(events.isEmpty(), "rename must not emit until the new name settles");

        clock.advance(QUIET);
        assertEquals(1, events.size(), "an in-tree rename is a single event, not delete + ready");
        StableEvent e = events.get(0);
        assertEquals(StableEvent.Kind.RENAMED, e.kind());
        assertEquals(Path.of("export.arw"), e.relativePath());
        assertEquals(Path.of("export.tmp"), e.oldRelativePath());
    }

    @Test
    void inTreeRenameDropsThePendingSettleOfTheOldName() {
        watcher.accept(event(EventKind.CREATED, "export.tmp", null)); // mid-write tmp file
        clock.advance(Duration.ofSeconds(1));                          // settle pending, not due
        watcher.accept(event(EventKind.RENAMED, "export.arw", "export.tmp"));

        clock.advance(QUIET);
        assertEquals(1, events.size(), "the old name must not also surface as READY/DELETED");
        assertEquals(StableEvent.Kind.RENAMED, events.get(0).kind());
        assertEquals(Path.of("export.arw"), events.get(0).relativePath());
    }

    @Test
    void renameOutOfTreeEmitsDeletedImmediately() {
        watcher.accept(event(EventKind.RENAMED, null, "left.arw"));
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.DELETED, events.get(0).kind());
        assertEquals(Path.of("left.arw"), events.get(0).relativePath());
    }

    @Test
    void renameIntoTreeSettlesAsReady() {
        watcher.accept(event(EventKind.RENAMED, "arrived.arw", null));
        assertTrue(events.isEmpty());

        clock.advance(QUIET);
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
        assertEquals(Path.of("arrived.arw"), events.get(0).relativePath());
    }

    @Test
    void goneProbeDropsSilently() {
        probe.fallback = StabilityProbe.Result.GONE;

        watcher.accept(event(EventKind.CREATED, "vanished.jpg", null));
        clock.advance(QUIET);

        assertTrue(events.isEmpty(), "a file gone by settle time emits nothing (delete is separate)");
        assertEquals(0, clock.pendingTasks(), "no lingering timers");
    }

    @Test
    void overflowIsForwarded() {
        watcher.accept(event(EventKind.OVERFLOW, null, null));
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.OVERFLOW, events.get(0).kind());
    }

    @Test
    void directoriesAreNotSurfacedButFilesAre(@TempDir Path dir) throws IOException {
        // Real probe + real filesystem so the directory check is genuinely exercised.
        StableFileWatcher fileOnly = StableFileWatcher.builder(events::add)
                .quietPeriod(QUIET).scheduler(clock).build();

        Path sub = Files.createDirectory(dir.resolve("camera"));
        Path file = dir.resolve("photo.jpg");
        Files.writeString(file, "jpeg");

        // Mirrors copying a file into a subfolder: the folder's mtime bumps AND a file appears.
        fileOnly.accept(new FileEvent(1, dir, dir.relativize(sub), null, EventKind.CREATED, seq++));
        fileOnly.accept(new FileEvent(1, dir, dir.relativize(file), null, EventKind.CREATED, seq++));
        clock.advance(QUIET);

        assertEquals(1, events.size(), "the subfolder must not surface, only the file");
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
        assertEquals(Path.of("photo.jpg"), events.get(0).relativePath());
    }

    @Test
    void directoriesSurfaceWhenOptedIn(@TempDir Path dir) throws IOException {
        StableFileWatcher withDirs = StableFileWatcher.builder(events::add)
                .quietPeriod(QUIET).scheduler(clock).includeDirectories(true).build();

        Path sub = Files.createDirectory(dir.resolve("camera"));
        withDirs.accept(new FileEvent(1, dir, dir.relativize(sub), null, EventKind.CREATED, seq++));
        clock.advance(QUIET);

        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
        assertEquals(Path.of("camera"), events.get(0).relativePath());
    }

    @Test
    void longWriteBurstCollapsesToSingleReady() {
        watcher.accept(event(EventKind.CREATED, "big.mov", null));
        for (int i = 0; i < 5; i++) {
            clock.advance(Duration.ofSeconds(1)); // each MODIFIED keeps resetting the 2s timer
            watcher.accept(event(EventKind.MODIFIED, "big.mov", null));
        }
        assertTrue(events.isEmpty(), "still being written");

        clock.advance(QUIET);
        assertEquals(1, events.size());
        assertEquals(StableEvent.Kind.READY, events.get(0).kind());
    }
}

package com.avantra.folderwatch;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Turns the raw {@link FileEvent} stream into "settled" {@link StableEvent}s, surfacing a file only
 * once it has stopped being written.
 *
 * <p><b>Algorithm</b> (per affected path):
 * <ol>
 *   <li>{@code CREATED}/{@code MODIFIED} (and the new name of a {@code RENAMED}) start or reset a
 *       <em>quiet-period</em> timer. Repeated writes keep resetting it (debounce).</li>
 *   <li>When the timer fires, a {@link StabilityProbe} checks whether a writer still holds the file.
 *       {@code READY} → emit {@link StableEvent.Kind#READY}; {@code BUSY} → reschedule with backoff;
 *       {@code GONE} → drop silently (a delete is or will be reported).</li>
 *   <li>{@code DELETED} cancels any pending timer and emits {@link StableEvent.Kind#DELETED}.</li>
 *   <li>{@code OVERFLOW} is forwarded so the caller can rescan.</li>
 * </ol>
 *
 * <p>A rename <em>within</em> the watched tree surfaces as a single
 * {@link StableEvent.Kind#RENAMED} carrying both old and new paths, emitted once the new name has
 * settled (so a rename-then-write is still awaited). A rename <em>out of</em> the tree surfaces as
 * {@link StableEvent.Kind#DELETED}; a rename <em>into</em> the tree behaves like a new file and
 * surfaces as {@link StableEvent.Kind#READY}.
 *
 * <p>Note on folders: deleting or moving out a <em>directory</em> yields a single
 * {@link StableEvent.Kind#DELETED} naming only the folder — {@code ReadDirectoryChangesW} never
 * enumerates the folder's children, so no per-file deletes follow. Treat a {@code DELETED} whose path
 * was a directory as "the whole subtree under this path is gone" and purge by prefix downstream.
 * (Per-file deletes arrive only when files are removed individually, e.g. a recursive Shift+Delete.)
 *
 * <p><b>Directories are not surfaced by default.</b> Adding an entry to a directory bumps that
 * directory's last-write time, so the kernel reports the directory as modified too — and because a
 * directory stops changing as soon as the entry is added, it would otherwise "settle" (and emit
 * READY) <em>before</em> the file inside it finishes copying. Since a directory never finishes
 * being written, settled {@code READY}/{@code RENAMED} events are emitted for regular files only.
 * Enable {@link Builder#includeDirectories(boolean)} to opt back in.
 *
 * <p>Tuned for media ingestion (large ARW/video files, rare writes, latency-tolerant): the defaults
 * use a 2&nbsp;s quiet period, the rename-in-place probe, and a 500&nbsp;ms→5&nbsp;s backoff that
 * retries indefinitely — so a multi-minute copy of a large file is awaited rather than mis-reported.
 *
 * <p>Thread-safe. Multiple roots may feed a single instance; paths are keyed absolutely.
 */
public final class StableFileWatcher implements Consumer<FileEvent>, AutoCloseable {

    private final Duration quietPeriod;
    private final List<Duration> backoff;
    private final StabilityProbe probe;
    private final Scheduler scheduler;
    private final boolean ownsScheduler;
    private final boolean includeDirectories;
    private final Consumer<StableEvent> sink;

    private final Object lock = new Object();
    private final Map<Path, Pending> pending = new ConcurrentHashMap<>();

    private static final class Pending {
        final Path root;
        final Path relativePath;
        Path renamedFrom; // non-null => settling emits RENAMED(renamedFrom -> relativePath)
        long generation;
        int attempt;
        Scheduler.Cancellable cancellable;

        Pending(Path root, Path relativePath) {
            this.root = root;
            this.relativePath = relativePath;
        }
    }

    private StableFileWatcher(Builder b) {
        this.quietPeriod = b.quietPeriod;
        this.backoff = b.backoff;
        this.probe = b.probe;
        this.scheduler = b.scheduler != null ? b.scheduler : Scheduler.systemScheduler();
        this.ownsScheduler = b.scheduler == null;
        this.includeDirectories = b.includeDirectories;
        this.sink = Objects.requireNonNull(b.sink, "sink");
    }

    public static Builder builder(Consumer<StableEvent> sink) {
        return new Builder(sink);
    }

    /** Wire this watcher to a {@link FolderWatcher} as its listener and return this. */
    public StableFileWatcher attachTo(FolderWatcher raw) {
        raw.setListener(this);
        return this;
    }

    @Override
    public void accept(FileEvent ev) {
        List<StableEvent> out = new ArrayList<>(2);
        synchronized (lock) {
            switch (ev.kind()) {
                case CREATED, MODIFIED -> touch(ev.root(), ev.relativePath(), null);
                // A folder delete/move-out arrives as a single DELETED (or rename-out) naming only the
                // folder; the kernel never lists its children, so downstream should treat a delete
                // whose path was a directory as "the whole subtree is gone" (purge by prefix).
                case DELETED -> out.add(remove(ev.root(), ev.relativePath()));
                case RENAMED -> {
                    Path oldRel = ev.oldRelativePath();
                    Path newRel = ev.relativePath();
                    if (oldRel != null && newRel != null) {
                        // In-tree rename: drop the old name's pending settle without emitting, then
                        // settle the new name carrying the origin so it surfaces as one RENAMED.
                        cancelSilently(ev.root(), oldRel);
                        touch(ev.root(), newRel, oldRel);
                    } else if (oldRel != null) {
                        out.add(remove(ev.root(), oldRel)); // renamed out of the tree -> gone
                    } else if (newRel != null) {
                        touch(ev.root(), newRel, null);      // renamed into the tree -> like a new file
                    }
                }
                case OVERFLOW -> out.add(StableEvent.overflow(ev.root()));
            }
        }
        out.forEach(sink); // emit outside the lock so the sink can't deadlock the state machine
    }

    private void touch(Path root, Path relativePath, Path renamedFrom) {
        if (relativePath == null) {
            return;
        }
        Path abs = root.resolve(relativePath);
        Pending p = pending.computeIfAbsent(abs, k -> new Pending(root, relativePath));
        p.generation++;
        p.attempt = 0;
        if (renamedFrom != null) {
            p.renamedFrom = renamedFrom; // sticky: keep the origin even if more writes follow
        }
        if (p.cancellable != null) {
            p.cancellable.cancel();
        }
        long gen = p.generation;
        p.cancellable = scheduler.schedule(() -> onSettle(abs, gen), quietPeriod);
    }

    private StableEvent remove(Path root, Path relativePath) {
        cancelSilently(root, relativePath);
        return StableEvent.deleted(root, relativePath);
    }

    private void cancelSilently(Path root, Path relativePath) {
        Pending p = pending.remove(root.resolve(relativePath));
        if (p != null && p.cancellable != null) {
            p.cancellable.cancel();
        }
    }

    private void onSettle(Path abs, long generation) {
        StableEvent toEmit = null;
        synchronized (lock) {
            Pending p = pending.get(abs);
            if (p == null || p.generation != generation) {
                return; // superseded by a newer write, a delete, or already settled
            }
            if (!includeDirectories && Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS)) {
                pending.remove(abs); // a directory's mtime bump is not a finished write — drop it
                return;
            }
            switch (probe.probe(abs)) {
                case READY -> {
                    pending.remove(abs);
                    toEmit = p.renamedFrom != null
                            ? StableEvent.renamed(p.root, p.relativePath, p.renamedFrom)
                            : StableEvent.ready(p.root, p.relativePath);
                }
                case GONE -> pending.remove(abs); // delete will be / was reported separately
                case BUSY -> {
                    Duration delay = backoff.get(Math.min(p.attempt, backoff.size() - 1));
                    p.attempt++;
                    // Same generation: this is a continuation, not a reset. A concurrent write
                    // bumps the generation and cancels this, so the continuation becomes stale.
                    p.cancellable = scheduler.schedule(() -> onSettle(abs, generation), delay);
                }
            }
        }
        if (toEmit != null) {
            sink.accept(toEmit);
        }
    }

    @Override
    public void close() {
        if (ownsScheduler) {
            scheduler.shutdown();
        }
    }

    /** Fluent builder. Sensible media-ingestion defaults; override what you need. */
    public static final class Builder {
        private final Consumer<StableEvent> sink;
        private Duration quietPeriod = Duration.ofSeconds(2);
        private List<Duration> backoff = List.of(
                Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5));
        private StabilityProbe probe = StabilityProbe.RENAME_IN_PLACE;
        private Scheduler scheduler; // null → owned system scheduler
        private boolean includeDirectories = false;

        private Builder(Consumer<StableEvent> sink) {
            this.sink = sink;
        }

        /** How long a path must be quiet (no further writes) before it is probed. */
        public Builder quietPeriod(Duration quietPeriod) {
            this.quietPeriod = Objects.requireNonNull(quietPeriod);
            return this;
        }

        /** Retry delays used while the probe reports BUSY; the last entry repeats indefinitely. */
        public Builder backoff(List<Duration> backoff) {
            if (backoff.isEmpty()) {
                throw new IllegalArgumentException("backoff must have at least one delay");
            }
            this.backoff = List.copyOf(backoff);
            return this;
        }

        public Builder probe(StabilityProbe probe) {
            this.probe = Objects.requireNonNull(probe);
            return this;
        }

        /** Inject a scheduler (e.g. a deterministic one for tests). If unset, one is created/owned. */
        public Builder scheduler(Scheduler scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        /**
         * Whether to surface settled directory events. Default {@code false}: only regular files
         * emit {@code READY}/{@code RENAMED}, so a copied-into subfolder does not "settle" ahead of
         * the file it received.
         */
        public Builder includeDirectories(boolean includeDirectories) {
            this.includeDirectories = includeDirectories;
            return this;
        }

        public StableFileWatcher build() {
            return new StableFileWatcher(this);
        }
    }
}

package com.avantra.folderwatch;

import java.nio.file.Path;

/**
 * A settled event emitted by {@link StableFileWatcher}: the noisy {@link FileEvent} stream reduced
 * to what downstream ingestion actually cares about.
 *
 * @param kind            {@link Kind#READY}, {@link Kind#DELETED}, {@link Kind#RENAMED} or
 *                        {@link Kind#OVERFLOW}
 * @param root            the watched root
 * @param relativePath    path relative to {@code root}; the (new) path for {@link Kind#RENAMED};
 *                        {@code null} for {@link Kind#OVERFLOW}
 * @param oldRelativePath the previous path for {@link Kind#RENAMED}; {@code null} otherwise
 */
public record StableEvent(Kind kind, Path root, Path relativePath, Path oldRelativePath) {

    public enum Kind {
        /** A file finished being written (or created) and is no longer held open by a writer. */
        READY,
        /** A file was removed. */
        DELETED,
        /**
         * A file was renamed within the watched tree and the new name has settled. Carries both
         * {@link #relativePath()} (new) and {@link #oldRelativePath()} (old).
         */
        RENAMED,
        /** Events were lost; the caller should rescan {@code root}. */
        OVERFLOW
    }

    public Path absolutePath() {
        return relativePath == null ? null : root.resolve(relativePath);
    }

    /** Absolute previous path for a {@link Kind#RENAMED} event, else {@code null}. */
    public Path oldAbsolutePath() {
        return oldRelativePath == null ? null : root.resolve(oldRelativePath);
    }

    static StableEvent ready(Path root, Path rel) {
        return new StableEvent(Kind.READY, root, rel, null);
    }

    static StableEvent deleted(Path root, Path rel) {
        return new StableEvent(Kind.DELETED, root, rel, null);
    }

    static StableEvent renamed(Path root, Path newRel, Path oldRel) {
        return new StableEvent(Kind.RENAMED, root, newRel, oldRel);
    }

    static StableEvent overflow(Path root) {
        return new StableEvent(Kind.OVERFLOW, root, null, null);
    }
}

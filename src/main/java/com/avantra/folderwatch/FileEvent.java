package com.avantra.folderwatch;

import java.nio.file.Path;

/**
 * A single raw filesystem change within a watched tree.
 *
 * @param watchId         the id returned by {@link FolderWatcher#watch}
 * @param root            the watched root directory (absolute)
 * @param relativePath    path of the affected entry relative to {@code root}; {@code null} for
 *                        {@link EventKind#OVERFLOW} and for a {@link EventKind#RENAMED} whose target
 *                        left the watched tree
 * @param oldRelativePath previous path for {@link EventKind#RENAMED} (else {@code null})
 * @param kind            what happened
 * @param sequenceNumber  monotonically increasing per {@link FolderWatcher}, useful for ordering
 *                        and de-duplication
 */
public record FileEvent(
        int watchId,
        Path root,
        Path relativePath,
        Path oldRelativePath,
        EventKind kind,
        long sequenceNumber) {

    /** Absolute path of the affected entry, or {@code null} when {@link #relativePath()} is null. */
    public Path absolutePath() {
        return relativePath == null ? null : root.resolve(relativePath);
    }
}

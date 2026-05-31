package com.avantra.folderwatch;

/**
 * The raw kind of change reported by {@code ReadDirectoryChangesW}, normalised into a small enum.
 *
 * <p>These are the <em>unfiltered</em> events. Downstream code that only cares about
 * "files that finished being written" should consume {@link StableFileWatcher} instead, which
 * collapses bursts of {@link #CREATED}/{@link #MODIFIED} into a single {@code READY}.
 */
public enum EventKind {
    /** A file or directory was added ({@code FILE_ACTION_ADDED}). */
    CREATED,
    /** A file's contents or attributes changed ({@code FILE_ACTION_MODIFIED}). */
    MODIFIED,
    /** A file or directory was removed ({@code FILE_ACTION_REMOVED}). */
    DELETED,
    /**
     * A file or directory was renamed. The event carries both
     * {@link FileEvent#oldRelativePath()} (may be {@code null} if the source was outside the
     * watched tree) and {@link FileEvent#relativePath()} (may be {@code null} if the target left
     * the tree). WIN32 delivers renames as an {@code OLD_NAME}/{@code NEW_NAME} pair; these are
     * coalesced into one event.
     */
    RENAMED,
    /**
     * The kernel's notification buffer overflowed and one or more events were lost
     * ({@code ERROR_NOTIFY_ENUM_DIR}, surfaced as a zero-length completion). The watched subtree
     * should be rescanned. {@link FileEvent#relativePath()} is {@code null} for this kind.
     */
    OVERFLOW
}

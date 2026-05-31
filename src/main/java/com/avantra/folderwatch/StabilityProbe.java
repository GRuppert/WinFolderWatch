package com.avantra.folderwatch;

import java.io.File;
import java.nio.file.Path;

/**
 * Tests whether a file has stopped being written. Injectable so the {@link StableFileWatcher} state
 * machine can be unit-tested without real file locking.
 */
@FunctionalInterface
public interface StabilityProbe {

    enum Result {
        /** No writer holds the file; it is safe to consume. */
        READY,
        /** A writer still holds the file open; try again later. */
        BUSY,
        /** The file no longer exists. */
        GONE
    }

    Result probe(Path absolutePath);

    /**
     * The default Windows probe: attempt {@code File.renameTo(itself)}.
     *
     * <p>{@code File.renameTo} maps to {@code MoveFileExW}, which needs {@code DELETE} access on the
     * source. Any process that has the file open <em>without</em> {@code FILE_SHARE_DELETE} — the
     * default for cameras, importers, video recorders and image editors — makes the rename fail with
     * {@code ERROR_SHARING_VIOLATION}. So a successful self-rename is a reliable "no writer holds
     * this" signal, and it is instantaneous with no handle to leak.
     *
     * <p>Note this asks "can I rename it?" not literally "is anyone writing?"; the two differ only
     * for the rare writer that opens with {@code FILE_SHARE_DELETE}, which media tooling does not do.
     *
     * <p>{@code Files.move(path, path)} is deliberately avoided: the NIO spec lets implementations
     * short-circuit a move onto itself without touching the kernel, which would always "succeed".
     */
    StabilityProbe RENAME_IN_PLACE = absolutePath -> {
        File f = absolutePath.toFile();
        if (!f.exists()) {
            return Result.GONE;
        }
        if (f.renameTo(f)) {
            return Result.READY;
        }
        // A false return can mean "locked" or "vanished mid-probe"; disambiguate by re-checking.
        return f.exists() ? Result.BUSY : Result.GONE;
    };
}

package com.avantra.folderwatch;

import com.avantra.folderwatch.win32.Kernel32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Exercises the default {@link StabilityProbe#RENAME_IN_PLACE} probe against the real filesystem.
 * The "writer still holds it" case is Windows-specific and uses {@link Kernel32#createFile} to open
 * the file <em>without</em> {@code FILE_SHARE_DELETE} — exactly how a camera/exporter holds a file
 * mid-write.
 */
class RenameProbeTest {

    private final StabilityProbe probe = StabilityProbe.RENAME_IN_PLACE;

    @Test
    void readyWhenFileIsClosed(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("closed.arw");
        Files.writeString(f, "complete");
        assertEquals(StabilityProbe.Result.READY, probe.probe(f));
    }

    @Test
    void goneWhenFileMissing(@TempDir Path dir) {
        assertEquals(StabilityProbe.Result.GONE, probe.probe(dir.resolve("nope.arw")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void busyWhileWriterHoldsHandleWithoutDeleteShare(@TempDir Path dir) throws IOException {
        Path f = dir.resolve("inflight.mov");
        Files.writeString(f, "partial");

        // Open like a writer that does not permit deletion/rename while it holds the file.
        long handle = Kernel32.createFile(
                f.toString(),
                Kernel32.GENERIC_WRITE,
                Kernel32.FILE_SHARE_READ, // crucially NOT FILE_SHARE_DELETE
                Kernel32.OPEN_EXISTING,
                Kernel32.FILE_ATTRIBUTE_NORMAL);
        try {
            assertEquals(StabilityProbe.Result.BUSY, probe.probe(f),
                    "rename must fail while a non-delete-sharing writer holds the file");
        } finally {
            Kernel32.closeHandle(handle);
        }

        assertEquals(StabilityProbe.Result.READY, probe.probe(f),
                "once the writer's handle is closed the file is renamable again");
    }
}

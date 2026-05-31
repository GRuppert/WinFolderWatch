package com.avantra.folderwatch.win32;

import com.avantra.folderwatch.EventKind;
import com.avantra.folderwatch.win32.FileNotifyInformation.Change;
import com.avantra.folderwatch.win32.FileNotifyInformation.Notification;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

import static com.avantra.folderwatch.win32.FileNotifyInformation.FILE_ACTION_ADDED;
import static com.avantra.folderwatch.win32.FileNotifyInformation.FILE_ACTION_MODIFIED;
import static com.avantra.folderwatch.win32.FileNotifyInformation.FILE_ACTION_REMOVED;
import static com.avantra.folderwatch.win32.FileNotifyInformation.FILE_ACTION_RENAMED_NEW_NAME;
import static com.avantra.folderwatch.win32.FileNotifyInformation.FILE_ACTION_RENAMED_OLD_NAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the {@code FILE_NOTIFY_INFORMATION} record walker and rename coalescing against
 * hand-built buffers — no kernel call involved, so it runs on any platform.
 */
class FileNotifyInformationTest {

    private record Rec(int action, String name) {
    }

    /** Encode records exactly as {@code ReadDirectoryChangesW} would: 4-byte-aligned, UTF-16LE names. */
    private static MemorySegment encode(Arena arena, List<Rec> recs, long[] outValidBytes) {
        int total = 0;
        int[] padded = new int[recs.size()];
        for (int i = 0; i < recs.size(); i++) {
            int raw = 12 + recs.get(i).name().length() * 2;
            padded[i] = (raw + 3) & ~3; // round up to a 4-byte boundary
            total += padded[i];
        }
        MemorySegment seg = arena.allocate(Math.max(total, 1), 8);
        int offset = 0;
        for (int i = 0; i < recs.size(); i++) {
            Rec r = recs.get(i);
            int next = (i == recs.size() - 1) ? 0 : padded[i];
            seg.set(ValueLayout.JAVA_INT, offset, next);
            seg.set(ValueLayout.JAVA_INT, offset + 4, r.action());
            seg.set(ValueLayout.JAVA_INT, offset + 8, r.name().length() * 2);
            for (int j = 0; j < r.name().length(); j++) {
                seg.setAtIndex(ValueLayout.JAVA_CHAR, (offset + 12) / 2 + j, r.name().charAt(j));
            }
            offset += padded[i];
        }
        outValidBytes[0] = total;
        return seg;
    }

    private static MemorySegment encode(Arena arena, List<Rec> recs) {
        return encode(arena, recs, new long[1]);
    }

    @Test
    void parsesSingleRecord() {
        try (Arena arena = Arena.ofConfined()) {
            long[] valid = new long[1];
            MemorySegment buf = encode(arena, List.of(new Rec(FILE_ACTION_ADDED, "photo.arw")), valid);

            List<Notification> got = FileNotifyInformation.parse(buf, valid[0]);

            assertEquals(1, got.size());
            assertEquals(FILE_ACTION_ADDED, got.get(0).action());
            assertEquals("photo.arw", got.get(0).name());
        }
    }

    @Test
    void walksMultipleRecordsAndReadsSubdirNames() {
        try (Arena arena = Arena.ofConfined()) {
            long[] valid = new long[1];
            MemorySegment buf = encode(arena, List.of(
                    new Rec(FILE_ACTION_ADDED, "a.jpg"),
                    new Rec(FILE_ACTION_MODIFIED, "sub\\b.arw")), valid);

            List<Notification> got = FileNotifyInformation.parse(buf, valid[0]);

            assertEquals(2, got.size());
            assertEquals("a.jpg", got.get(0).name());
            assertEquals(FILE_ACTION_MODIFIED, got.get(1).action());
            assertEquals("sub\\b.arw", got.get(1).name());
        }
    }

    @Test
    void zeroValidBytesMeansOverflowAndYieldsNothing() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = encode(arena, List.of(new Rec(FILE_ACTION_ADDED, "x")));
            assertTrue(FileNotifyInformation.parse(buf, 0).isEmpty());
        }
    }

    @Test
    void coalescesRenamePairIntoSingleChange() {
        List<Notification> notifications = List.of(
                new Notification(FILE_ACTION_RENAMED_OLD_NAME, "export.tmp"),
                new Notification(FILE_ACTION_RENAMED_NEW_NAME, "export.arw"));

        List<Change> changes = FileNotifyInformation.coalesce(notifications);

        assertEquals(1, changes.size());
        Change c = changes.get(0);
        assertEquals(EventKind.RENAMED, c.kind());
        assertEquals("export.arw", c.name());
        assertEquals("export.tmp", c.oldName());
    }

    @Test
    void loneOldNameMeansRenamedOutOfTree() {
        List<Change> changes = FileNotifyInformation.coalesce(
                List.of(new Notification(FILE_ACTION_RENAMED_OLD_NAME, "gone.arw")));

        assertEquals(1, changes.size());
        assertEquals(EventKind.RENAMED, changes.get(0).kind());
        assertNull(changes.get(0).name());
        assertEquals("gone.arw", changes.get(0).oldName());
    }

    @Test
    void loneNewNameMeansRenamedIntoTree() {
        List<Change> changes = FileNotifyInformation.coalesce(
                List.of(new Notification(FILE_ACTION_RENAMED_NEW_NAME, "arrived.arw")));

        assertEquals(1, changes.size());
        assertEquals(EventKind.RENAMED, changes.get(0).kind());
        assertEquals("arrived.arw", changes.get(0).name());
        assertNull(changes.get(0).oldName());
    }

    @Test
    void mapsPlainActionsToKinds() {
        List<Change> changes = FileNotifyInformation.coalesce(List.of(
                new Notification(FILE_ACTION_ADDED, "a"),
                new Notification(FILE_ACTION_REMOVED, "b"),
                new Notification(FILE_ACTION_MODIFIED, "c")));

        assertEquals(EventKind.CREATED, changes.get(0).kind());
        assertEquals(EventKind.DELETED, changes.get(1).kind());
        assertEquals(EventKind.MODIFIED, changes.get(2).kind());
    }

    @Test
    void endToEndParseThenCoalesce() {
        try (Arena arena = Arena.ofConfined()) {
            long[] valid = new long[1];
            MemorySegment buf = encode(arena, List.of(
                    new Rec(FILE_ACTION_RENAMED_OLD_NAME, "DSC0001.tmp"),
                    new Rec(FILE_ACTION_RENAMED_NEW_NAME, "DSC0001.arw"),
                    new Rec(FILE_ACTION_ADDED, "DSC0001.jpg")), valid);

            List<Change> changes = FileNotifyInformation.coalesce(
                    FileNotifyInformation.parse(buf, valid[0]));

            assertEquals(2, changes.size());
            assertEquals(EventKind.RENAMED, changes.get(0).kind());
            assertEquals("DSC0001.arw", changes.get(0).name());
            assertEquals(EventKind.CREATED, changes.get(1).kind());
            assertEquals("DSC0001.jpg", changes.get(1).name());
        }
    }
}

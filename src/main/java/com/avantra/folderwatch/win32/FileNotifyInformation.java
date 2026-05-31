package com.avantra.folderwatch.win32;

import com.avantra.folderwatch.EventKind;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Parser for the variable-length {@code FILE_NOTIFY_INFORMATION} records that
 * {@code ReadDirectoryChangesW} writes into the completion buffer.
 *
 * <pre>{@code
 * typedef struct _FILE_NOTIFY_INFORMATION {
 *   DWORD NextEntryOffset;   // +0  byte offset to next record, 0 = last
 *   DWORD Action;            // +4  FILE_ACTION_*
 *   DWORD FileNameLength;    // +8  length of FileName in BYTES (not chars)
 *   WCHAR FileName[1];       // +12 UTF-16LE, NOT null-terminated
 * } FILE_NOTIFY_INFORMATION;
 * }</pre>
 *
 * <p>The methods here are pure (no native calls) so they can be unit-tested against synthetic
 * buffers.
 */
public final class FileNotifyInformation {

    // FILE_ACTION_* constants.
    public static final int FILE_ACTION_ADDED = 0x1;
    public static final int FILE_ACTION_REMOVED = 0x2;
    public static final int FILE_ACTION_MODIFIED = 0x3;
    public static final int FILE_ACTION_RENAMED_OLD_NAME = 0x4;
    public static final int FILE_ACTION_RENAMED_NEW_NAME = 0x5;

    private static final int FIELD_NEXT_OFFSET = 0;
    private static final int FIELD_ACTION = 4;
    private static final int FIELD_NAME_LENGTH = 8;
    private static final int FIELD_NAME = 12;

    private FileNotifyInformation() {
    }

    /** One decoded record: a WIN32 action plus the affected name, relative to the watch root. */
    public record Notification(int action, String name) {
    }

    /**
     * A change after rename pairing has been applied. {@code oldName} is non-null only for
     * {@link EventKind#RENAMED}.
     */
    public record Change(EventKind kind, String name, String oldName) {
    }

    /**
     * Walk the record chain and decode each entry.
     *
     * @param buffer     the completion buffer
     * @param validBytes number of bytes actually written (the {@code lpBytesReturned} value); a
     *                   value of {@code 0} means overflow and yields an empty list
     */
    public static List<Notification> parse(MemorySegment buffer, long validBytes) {
        List<Notification> out = new ArrayList<>();
        if (validBytes <= 0) {
            return out;
        }
        long offset = 0;
        while (true) {
            int next = buffer.get(ValueLayout.JAVA_INT, offset + FIELD_NEXT_OFFSET);
            int action = buffer.get(ValueLayout.JAVA_INT, offset + FIELD_ACTION);
            int nameLenBytes = buffer.get(ValueLayout.JAVA_INT, offset + FIELD_NAME_LENGTH);

            String name = readWideString(buffer, offset + FIELD_NAME, nameLenBytes);
            out.add(new Notification(action, name));

            if (next == 0) {
                break;
            }
            offset += next;
            if (offset >= validBytes) {
                break; // defensive: malformed chain
            }
        }
        return out;
    }

    /**
     * Collapse adjacent {@code RENAMED_OLD_NAME}/{@code RENAMED_NEW_NAME} pairs into a single
     * {@link EventKind#RENAMED} change. Lone halves (rename across the watch boundary) are emitted
     * with the missing side {@code null}.
     */
    public static List<Change> coalesce(List<Notification> notifications) {
        List<Change> out = new ArrayList<>();
        for (int i = 0; i < notifications.size(); i++) {
            Notification n = notifications.get(i);
            switch (n.action()) {
                case FILE_ACTION_ADDED -> out.add(new Change(EventKind.CREATED, n.name(), null));
                case FILE_ACTION_REMOVED -> out.add(new Change(EventKind.DELETED, n.name(), null));
                case FILE_ACTION_MODIFIED -> out.add(new Change(EventKind.MODIFIED, n.name(), null));
                case FILE_ACTION_RENAMED_OLD_NAME -> {
                    Notification next = (i + 1 < notifications.size()) ? notifications.get(i + 1) : null;
                    if (next != null && next.action() == FILE_ACTION_RENAMED_NEW_NAME) {
                        out.add(new Change(EventKind.RENAMED, next.name(), n.name()));
                        i++; // consume the NEW_NAME half
                    } else {
                        // Renamed out of the watched tree: only the old name is known.
                        out.add(new Change(EventKind.RENAMED, null, n.name()));
                    }
                }
                case FILE_ACTION_RENAMED_NEW_NAME ->
                    // Renamed into the watched tree without a preceding OLD_NAME.
                        out.add(new Change(EventKind.RENAMED, n.name(), null));
                default -> {
                    // Unknown action: ignore rather than guess.
                }
            }
        }
        return out;
    }

    private static String readWideString(MemorySegment buffer, long byteOffset, int lengthBytes) {
        if (lengthBytes <= 0) {
            return "";
        }
        char[] chars = buffer.asSlice(byteOffset, lengthBytes).toArray(ValueLayout.JAVA_CHAR);
        return new String(chars);
    }
}

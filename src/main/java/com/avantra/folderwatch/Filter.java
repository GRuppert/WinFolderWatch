package com.avantra.folderwatch;

import java.util.EnumSet;

/**
 * Change categories the watcher subscribes to, mapped 1:1 to the {@code FILE_NOTIFY_CHANGE_*}
 * flags of {@code ReadDirectoryChangesW}.
 */
public enum Filter {
    FILE_NAME(0x00000001),
    DIR_NAME(0x00000002),
    ATTRIBUTES(0x00000004),
    SIZE(0x00000008),
    LAST_WRITE(0x00000010),
    LAST_ACCESS(0x00000020),
    CREATION(0x00000040),
    SECURITY(0x00000100);

    final int mask;

    Filter(int mask) {
        this.mask = mask;
    }

    /** A sensible default for content ingestion: name changes, size and last-write time. */
    public static EnumSet<Filter> defaults() {
        return EnumSet.of(FILE_NAME, DIR_NAME, SIZE, LAST_WRITE);
    }

    /** OR the WIN32 masks of every filter in the set into the single {@code dwNotifyFilter} value. */
    static int toBitmask(EnumSet<Filter> filters) {
        int bits = 0;
        for (Filter f : filters) {
            bits |= f.mask;
        }
        return bits;
    }
}

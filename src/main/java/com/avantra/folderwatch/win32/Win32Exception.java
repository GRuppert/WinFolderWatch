package com.avantra.folderwatch.win32;

/** Thrown when a WIN32 call fails; carries the {@code GetLastError} code. */
public final class Win32Exception extends RuntimeException {

    private final int errorCode;

    public Win32Exception(String function, int errorCode) {
        super(function + " failed: GetLastError=" + errorCode + " (0x" + Integer.toHexString(errorCode) + ")");
        this.errorCode = errorCode;
    }

    public int errorCode() {
        return errorCode;
    }
}

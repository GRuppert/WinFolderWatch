package com.avantra.folderwatch.win32;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Minimal {@code kernel32.dll} bindings via the Foreign Function &amp; Memory API.
 *
 * <p>Only the handful of calls needed to drive {@code ReadDirectoryChangesW} over an I/O
 * completion port are bound. Every binding captures {@code GetLastError} so failures carry a
 * diagnosable code.
 *
 * <p>Handles are passed around as {@code long} addresses for convenience and converted to
 * {@link MemorySegment} pointers only at the call boundary.
 */
public final class Kernel32 {

    // ---- Access / share / flags -------------------------------------------------------------
    public static final int GENERIC_READ = 0x80000000;
    public static final int GENERIC_WRITE = 0x40000000; // shares the bit value of FILE_FLAG_OVERLAPPED,
                                                         // but lives in a different parameter
    public static final int FILE_LIST_DIRECTORY = 0x0001;
    public static final int FILE_SHARE_READ = 0x0001;
    public static final int FILE_SHARE_WRITE = 0x0002;
    public static final int FILE_SHARE_DELETE = 0x0004;
    public static final int OPEN_EXISTING = 3;
    public static final int FILE_ATTRIBUTE_NORMAL = 0x80;
    public static final int FILE_FLAG_BACKUP_SEMANTICS = 0x02000000;
    public static final int FILE_FLAG_OVERLAPPED = 0x40000000;

    public static final long INVALID_HANDLE_VALUE = -1L;
    public static final int INFINITE = -1; // 0xFFFFFFFF as a DWORD

    // Common error codes worth recognising.
    public static final int ERROR_OPERATION_ABORTED = 995; // returned after CancelIoEx

    private static final Linker LINKER = Linker.nativeLinker();
    private static final Linker.Option CAPTURE = Linker.Option.captureCallState("GetLastError");
    private static final StructLayout CAPTURE_LAYOUT = Linker.Option.captureStateLayout();
    private static final VarHandle LAST_ERROR =
            CAPTURE_LAYOUT.varHandle(MemoryLayout.PathElement.groupElement("GetLastError"));

    private static final MethodHandle CREATE_FILE_W;
    private static final MethodHandle CREATE_IO_COMPLETION_PORT;
    private static final MethodHandle READ_DIRECTORY_CHANGES_W;
    private static final MethodHandle GET_QUEUED_COMPLETION_STATUS;
    private static final MethodHandle POST_QUEUED_COMPLETION_STATUS;
    private static final MethodHandle CANCEL_IO_EX;
    private static final MethodHandle CLOSE_HANDLE;

    static {
        SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32", Arena.global());

        CREATE_FILE_W = bind(k32, "CreateFileW", FunctionDescriptor.of(
                ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));

        CREATE_IO_COMPLETION_PORT = bind(k32, "CreateIoCompletionPort", FunctionDescriptor.of(
                ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT));

        READ_DIRECTORY_CHANGES_W = bind(k32, "ReadDirectoryChangesW", FunctionDescriptor.of(
                JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS));

        GET_QUEUED_COMPLETION_STATUS = bind(k32, "GetQueuedCompletionStatus", FunctionDescriptor.of(
                JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));

        POST_QUEUED_COMPLETION_STATUS = bind(k32, "PostQueuedCompletionStatus", FunctionDescriptor.of(
                JAVA_INT, ADDRESS, JAVA_INT, JAVA_LONG, ADDRESS));

        CANCEL_IO_EX = bind(k32, "CancelIoEx", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));

        CLOSE_HANDLE = bind(k32, "CloseHandle", FunctionDescriptor.of(JAVA_INT, ADDRESS));
    }

    private Kernel32() {
    }

    private static MethodHandle bind(SymbolLookup lookup, String name, FunctionDescriptor desc) {
        MemorySegment addr = lookup.find(name)
                .orElseThrow(() -> new IllegalStateException("kernel32!" + name + " not found"));
        return LINKER.downcallHandle(addr, desc, CAPTURE);
    }

    private static MemorySegment ptr(long handle) {
        return MemorySegment.ofAddress(handle);
    }

    private static int lastError(MemorySegment capture) {
        return (int) LAST_ERROR.get(capture, 0L);
    }

    /** Result of one {@link #getQueuedCompletionStatus} call. */
    public record Completion(boolean ok, int errorCode, int bytesTransferred, long completionKey) {
    }

    /**
     * Allocate a NUL-terminated UTF-16LE string. {@code WCHAR} is 16-bit and the native byte order
     * on Windows x64/ARM64 is little-endian, which matches {@link ValueLayout#JAVA_CHAR}.
     */
    public static MemorySegment allocateWide(Arena arena, String s) {
        int n = s.length();
        MemorySegment seg = arena.allocate((n + 1L) * Character.BYTES, Character.BYTES);
        for (int i = 0; i < n; i++) {
            seg.setAtIndex(JAVA_CHAR, i, s.charAt(i));
        }
        seg.setAtIndex(JAVA_CHAR, n, '\0');
        return seg;
    }

    /**
     * Thin {@code CreateFileW} wrapper.
     *
     * @throws Win32Exception if the open fails
     */
    public static long createFile(String path, int desiredAccess, int shareMode,
                                  int creationDisposition, int flagsAndAttributes) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment name = allocateWide(arena, path);
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            MemorySegment handle = (MemorySegment) CREATE_FILE_W.invoke(
                    capture,
                    name,
                    desiredAccess,
                    shareMode,
                    MemorySegment.NULL,
                    creationDisposition,
                    flagsAndAttributes,
                    MemorySegment.NULL);
            long h = handle.address();
            if (h == INVALID_HANDLE_VALUE) {
                throw new Win32Exception("CreateFileW(" + path + ")", lastError(capture));
            }
            return h;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Open a directory handle suitable for overlapped {@code ReadDirectoryChangesW}. The path is
     * given the {@code \\?\} long-path prefix so trees deeper than {@code MAX_PATH} work, and shared
     * for read/write/delete so watching never blocks other processes.
     *
     * @throws Win32Exception if the directory cannot be opened
     */
    public static long createWatchHandle(String directory) {
        String path = directory.startsWith("\\\\?\\") ? directory : "\\\\?\\" + directory;
        return createFile(path,
                FILE_LIST_DIRECTORY,
                FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OVERLAPPED);
    }

    /**
     * Create a completion port, or associate {@code fileHandle} with an existing one.
     *
     * @param fileHandle   the directory handle, or {@link #INVALID_HANDLE_VALUE} to create a bare port
     * @param existingPort an existing port, or {@code 0} to create a new one
     * @param completionKey the key delivered back by {@link #getQueuedCompletionStatus}
     * @throws Win32Exception on failure
     */
    public static long createIoCompletionPort(long fileHandle, long existingPort, long completionKey) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            MemorySegment port = (MemorySegment) CREATE_IO_COMPLETION_PORT.invoke(
                    capture, ptr(fileHandle), ptr(existingPort), completionKey, 0);
            long p = port.address();
            if (p == 0) {
                throw new Win32Exception("CreateIoCompletionPort", lastError(capture));
            }
            return p;
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * Queue an overlapped directory-change read. Returns immediately; the result is delivered via
     * the completion port. {@code buffer} and {@code overlapped} must stay alive until the
     * completion is dequeued.
     *
     * @throws Win32Exception if the read could not be queued
     */
    public static void readDirectoryChanges(long handle, MemorySegment buffer, int bufferLength,
                                            boolean watchSubtree, int notifyFilter,
                                            MemorySegment overlapped) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            int rc = (int) READ_DIRECTORY_CHANGES_W.invoke(
                    capture,
                    ptr(handle),
                    buffer,
                    bufferLength,
                    watchSubtree ? 1 : 0,
                    notifyFilter,
                    MemorySegment.NULL,   // lpBytesReturned: unused for overlapped reads
                    overlapped,
                    MemorySegment.NULL);  // no completion routine; we use the port
            if (rc == 0) {
                throw new Win32Exception("ReadDirectoryChangesW", lastError(capture));
            }
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Block until a completion is dequeued (or {@code timeoutMs} elapses). Never throws. */
    public static Completion getQueuedCompletionStatus(long port, int timeoutMs) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment bytes = arena.allocate(JAVA_INT);
            MemorySegment key = arena.allocate(JAVA_LONG);
            MemorySegment overlapped = arena.allocate(ADDRESS);
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            int rc = (int) GET_QUEUED_COMPLETION_STATUS.invoke(
                    capture, ptr(port), bytes, key, overlapped, timeoutMs);
            boolean ok = rc != 0;
            int err = ok ? 0 : lastError(capture);
            return new Completion(ok, err, bytes.get(JAVA_INT, 0), key.get(JAVA_LONG, 0));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Post a synthetic completion, used to wake the dequeue loop for shutdown. */
    public static void postQueuedCompletionStatus(long port, int bytes, long completionKey) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            int rc = (int) POST_QUEUED_COMPLETION_STATUS.invoke(
                    capture, ptr(port), bytes, completionKey, MemorySegment.NULL);
            if (rc == 0) {
                throw new Win32Exception("PostQueuedCompletionStatus", lastError(capture));
            }
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Cancel any pending I/O on {@code handle}. Best effort; ignores "nothing to cancel". */
    public static void cancelIoEx(long handle) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            CANCEL_IO_EX.invoke(capture, ptr(handle), MemorySegment.NULL);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /** Close a handle. Best effort. */
    public static void closeHandle(long handle) {
        if (handle == 0 || handle == INVALID_HANDLE_VALUE) {
            return;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment capture = arena.allocate(CAPTURE_LAYOUT);
            CLOSE_HANDLE.invoke(capture, ptr(handle));
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error e) {
            throw e;
        }
        return new RuntimeException(t);
    }
}

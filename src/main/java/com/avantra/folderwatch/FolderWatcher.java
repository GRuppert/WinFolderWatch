package com.avantra.folderwatch;

import com.avantra.folderwatch.win32.FileNotifyInformation;
import com.avantra.folderwatch.win32.FileNotifyInformation.Change;
import com.avantra.folderwatch.win32.Kernel32;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Recursive, real-time, non-blocking folder watcher for Windows, built directly on
 * {@code ReadDirectoryChangesW} bound to an I/O completion port via the Java FFM API — no native
 * DLL required.
 *
 * <p>A single background thread services the completion port for <em>all</em> watched roots.
 * Each root is watched recursively ({@code bWatchSubtree = TRUE}) with one kernel handle, so deep
 * trees do not require per-directory registration.
 *
 * <p>Events are delivered either by pulling from {@link #poll}/{@link #take}, or by registering a
 * {@link #setListener listener}. A listener runs on the completion thread, so it must be quick;
 * for heavy work, pull from the queue with your own pool. This class emits the <em>raw</em> event
 * stream; wrap it in {@link StableFileWatcher} to collapse write bursts into settled events.
 *
 * <p>Not reusable after {@link #close()}.
 */
public final class FolderWatcher implements AutoCloseable {

    private static final int BUFFER_SIZE = 64 * 1024;     // per-watch notification buffer
    private static final int OVERLAPPED_SIZE = 32;        // sizeof(OVERLAPPED) on x64/ARM64
    private static final long SHUTDOWN_KEY = 0L;          // watch ids start at 1, so 0 is free
    private static final int WAIT_TIMEOUT = 258;          // GetLastError on dequeue timeout

    private final long port;
    private final Thread loop;
    private final ConcurrentHashMap<Integer, Watch> watches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Watch> closing = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final AtomicLong sequence = new AtomicLong();
    private final BlockingQueue<FileEvent> queue = new LinkedBlockingQueue<>();

    private volatile boolean running = true;
    private volatile Consumer<FileEvent> listener;

    private record Watch(int id, long handle, Arena arena, MemorySegment buffer,
                         MemorySegment overlapped, Path root, int filterBits) {
    }

    private FolderWatcher(long port) {
        this.port = port;
        this.loop = Thread.ofPlatform().name("folderwatch-iocp").daemon(true).unstarted(this::runLoop);
        this.loop.start();
    }

    /** Create a watcher: opens a completion port and starts the servicing thread. */
    public static FolderWatcher create() {
        long port = Kernel32.createIoCompletionPort(Kernel32.INVALID_HANDLE_VALUE, 0, 0);
        return new FolderWatcher(port);
    }

    /**
     * Begin watching {@code root} and its entire subtree.
     *
     * @return an id usable with {@link #unwatch}
     * @throws com.avantra.folderwatch.win32.Win32Exception if the directory cannot be opened
     */
    public int watch(Path root, EnumSet<Filter> filters) {
        Path abs = root.toAbsolutePath().normalize();
        int id = nextId.getAndIncrement();
        long handle = Kernel32.createWatchHandle(abs.toString());
        Arena arena = Arena.ofShared();
        try {
            Kernel32.createIoCompletionPort(handle, port, id);
            MemorySegment buffer = arena.allocate(BUFFER_SIZE, 8);
            MemorySegment overlapped = arena.allocate(OVERLAPPED_SIZE, 8); // zero-initialised
            Watch w = new Watch(id, handle, arena, buffer, overlapped, abs, Filter.toBitmask(filters));
            watches.put(id, w);
            arm(w);
            return id;
        } catch (RuntimeException e) {
            arena.close();
            Kernel32.closeHandle(handle);
            watches.remove(id);
            throw e;
        }
    }

    /** Stop watching the given root. Pending kernel I/O is cancelled and resources reclaimed. */
    public void unwatch(int watchId) {
        Watch w = watches.remove(watchId);
        if (w == null) {
            return;
        }
        // Defer resource release until the cancelled read's completion is drained by the loop,
        // so the kernel never writes into a freed buffer.
        closing.put(watchId, w);
        Kernel32.cancelIoEx(w.handle);
    }

    /** Register a listener invoked on the completion thread, or {@code null} to use the queue. */
    public void setListener(Consumer<FileEvent> listener) {
        this.listener = listener;
    }

    /** Retrieve the next event, waiting up to the timeout. Returns {@code null} on timeout. */
    public FileEvent poll(long timeout, TimeUnit unit) throws InterruptedException {
        return queue.poll(timeout, unit);
    }

    /** Retrieve the next event, blocking until one is available. */
    public FileEvent take() throws InterruptedException {
        return queue.take();
    }

    @Override
    public void close() {
        if (!running) {
            return;
        }
        running = false;
        // Cancel all outstanding reads, then wake the loop so it can drain and release everything.
        for (Watch w : watches.values()) {
            closing.put(w.id, w);
            Kernel32.cancelIoEx(w.handle);
        }
        watches.clear();
        Kernel32.postQueuedCompletionStatus(port, 0, SHUTDOWN_KEY);
        try {
            loop.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // --- completion thread -----------------------------------------------------------------------

    private void runLoop() {
        while (running) {
            Kernel32.Completion c = Kernel32.getQueuedCompletionStatus(port, Kernel32.INFINITE);
            long key = c.completionKey();
            if (key == SHUTDOWN_KEY) {
                break; // running is already false; fall through to drain
            }
            Watch active = watches.get((int) key);
            if (active != null) {
                if (c.ok()) {
                    if (c.bytesTransferred() == 0) {
                        dispatch(overflow(active));
                    } else {
                        emit(active, c.bytesTransferred());
                    }
                    arm(active);
                }
                // !ok on an active watch means the read was aborted out from under us; the
                // unwatch/close path will have moved it to `closing` by now — ignore here.
            } else {
                release(closing.remove((int) key));
            }
        }
        drainAndRelease();
        Kernel32.closeHandle(port);
    }

    /** After shutdown, drain any cancelled completions still queued, then free all resources. */
    private void drainAndRelease() {
        while (true) {
            Kernel32.Completion c = Kernel32.getQueuedCompletionStatus(port, 100);
            if (!c.ok() && c.errorCode() == WAIT_TIMEOUT) {
                break;
            }
            release(closing.remove((int) c.completionKey()));
            if (closing.isEmpty()) {
                break;
            }
        }
        for (Watch w : closing.values()) {
            release(w);
        }
        closing.clear();
    }

    private void release(Watch w) {
        if (w == null) {
            return;
        }
        Kernel32.closeHandle(w.handle);
        try {
            w.arena.close();
        } catch (RuntimeException ignored) {
            // Arena may already be closed if a race occurred; nothing else to do.
        }
    }

    private void arm(Watch w) {
        try {
            Kernel32.readDirectoryChanges(w.handle, w.buffer, BUFFER_SIZE, true, w.filterBits, w.overlapped);
        } catch (RuntimeException e) {
            // Handle was closed concurrently (unwatch/close); stop re-arming this watch.
        }
    }

    private void emit(Watch w, int validBytes) {
        // Copy the bytes out before re-arming reuses the buffer (we parse before arm(), but copying
        // keeps the parser independent of buffer lifetime and is cheap at these event rates).
        byte[] raw = w.buffer.asSlice(0, validBytes).toArray(ValueLayout.JAVA_BYTE);
        try (Arena tmp = Arena.ofConfined()) {
            MemorySegment snapshot = tmp.allocate(validBytes, 8);
            MemorySegment.copy(raw, 0, snapshot, ValueLayout.JAVA_BYTE, 0, validBytes);
            List<Change> changes = FileNotifyInformation.coalesce(
                    FileNotifyInformation.parse(snapshot, validBytes));
            for (Change ch : changes) {
                dispatch(toEvent(w, ch));
            }
        }
    }

    private FileEvent toEvent(Watch w, Change ch) {
        Path rel = ch.name() == null ? null : Path.of(ch.name());
        Path oldRel = ch.oldName() == null ? null : Path.of(ch.oldName());
        return new FileEvent(w.id, w.root, rel, oldRel, ch.kind(), sequence.getAndIncrement());
    }

    private FileEvent overflow(Watch w) {
        return new FileEvent(w.id, w.root, null, null, EventKind.OVERFLOW, sequence.getAndIncrement());
    }

    private void dispatch(FileEvent event) {
        Consumer<FileEvent> l = listener;
        if (l != null) {
            l.accept(event);
        } else {
            queue.offer(event);
        }
    }
}

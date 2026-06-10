# FolderWatch

Recursive, real-time, non-blocking folder watching for Windows from Java — built directly on
`ReadDirectoryChangesW` over an I/O completion port via the **Foreign Function & Memory API**
(JDK 22+, developed on JDK 25). **No native DLL to build or ship.**

Tuned for media ingestion: large `.ARW`/video files, rare writes, latency-tolerant. Watches local
drives; symlinks/junctions are out of scope by design.

## Layers

| Layer | Responsibility |
|---|---|
| [`win32.Kernel32`](src/main/java/com/avantra/folderwatch/win32/Kernel32.java) | Thin FFM bindings: `CreateFileW`, `CreateIoCompletionPort`, `ReadDirectoryChangesW`, `GetQueuedCompletionStatus`, `CancelIoEx`, … with `GetLastError` capture |
| [`win32.FileNotifyInformation`](src/main/java/com/avantra/folderwatch/win32/FileNotifyInformation.java) | Pure parser for the variable-length notification records + rename pairing |
| [`FolderWatcher`](src/main/java/com/avantra/folderwatch/FolderWatcher.java) | One IOCP servicing thread for all roots; emits the **raw** `FileEvent` stream |
| [`StableFileWatcher`](src/main/java/com/avantra/folderwatch/StableFileWatcher.java) | Collapses write bursts into **settled** `StableEvent`s (READY/DELETED/OVERFLOW) |

## Why FFM over JNI

On JDK 25 there is no DLL: Java calls `kernel32` directly. No MSVC/CMake toolchain, no per-arch
binaries, no JNI loader, no upcalls — the IOCP servicing thread is a plain Java thread that *blocks*
in the `GetQueuedCompletionStatus` downcall. Per-call overhead is irrelevant at filesystem event
rates.

## "Only finished writes" — the stable layer

`ReadDirectoryChangesW` fires many `MODIFIED` events while a file is being written. `StableFileWatcher`
surfaces a path only once it has settled:

1. `CREATED`/`MODIFIED` (and a rename's new name) start/reset a **quiet-period** timer (default 2 s).
2. When it fires, a `StabilityProbe` checks whether a writer still holds the file:
   - **READY** → emit `READY`
   - **BUSY** → reschedule with backoff (500 ms → 5 s, retries indefinitely)
   - **GONE** → drop (a delete is reported separately)
3. `DELETED` cancels the timer and emits `DELETED`.

An in-tree rename surfaces as a single `RENAMED(old → new)` once the new name settles; a rename out
of the tree becomes `DELETED`, a rename into the tree becomes `READY`.

**Directories are not surfaced as READY by default.** Adding an entry bumps the parent directory's
last-write time, so the kernel reports the directory as modified too. Because a directory stops
changing as soon as the entry is added, it would otherwise settle (and emit `READY`) *before* the
file inside it finishes copying. Settled `READY`/`RENAMED` events are emitted for regular files only;
opt back in with `.includeDirectories(true)`.

**A folder delete/move truncates the subtree.** `ReadDirectoryChangesW` reports neither an entry's
type nor a directory's children, so deleting a folder (or sending it to the Recycle Bin, which is a
move out of the tree) yields a *single* `DELETED` naming only the folder — nothing about the files
inside. Downstream should treat a `DELETED` whose path was a directory as "the whole subtree under
this path is gone" and purge by prefix. (Per-file `DELETED` events arrive only when files are removed
individually, e.g. a recursive `Shift+Delete`.)

The default probe is **`renameTo(self)`** — `MoveFileExW` needs `DELETE` access on the source, so it
fails with `ERROR_SHARING_VIOLATION` while any writer holds the file open without `FILE_SHARE_DELETE`
(cameras, importers, recorders, editors). A successful self-rename is therefore a reliable
"no writer holds this" signal, instantaneous, with no handle to leak.

## Usage

```java
try (FolderWatcher watcher = FolderWatcher.create();
     StableFileWatcher stable = StableFileWatcher.builder(event -> {
             switch (event.kind()) {
                 case READY    -> ingest(event.absolutePath());
                 case RENAMED  -> rename(event.oldAbsolutePath(), event.absolutePath());
                 case DELETED  -> forget(event.absolutePath());
                 case OVERFLOW -> rescan(event.root());
             }
         })
         .quietPeriod(Duration.ofSeconds(2))   // defaults shown
         .build()) {

    stable.attachTo(watcher);
    watcher.watch(Path.of("D:\\Incoming"), Filter.defaults()); // recursive
    // ... runs until close()
}
```

Or consume the raw stream directly via `watcher.take()` / `watcher.poll(timeout, unit)`.

## Test GUI

A small Swing harness ([`gui.WatchGui`](src/main/java/com/avantra/folderwatch/gui/WatchGui.java))
for trying it on a real machine: pick a folder, Start/Stop, see whether the watch is active, and
watch events stream into a colour-coded table.

```
mvn -q -DskipTests package
java -jar target/folderwatch-0.1.0.jar
```

The jar's manifest sets the main class and `Enable-Native-Access: ALL-UNNAMED`, so it also runs by
double-clicking, with no flags or warnings. Controls:

- **Choose folder…** then **Start watching** (watches recursively).
- **View**: *Settled* (READY/RENAMED/DELETED — the product stream), *Raw* (every kernel event,
  including MODIFIED bursts), or *Both*.
- **Quiet period (ms)**: the settle window — lower it (e.g. 300) for snappier feedback while testing.
- Status bar shows `● Watching: <path>` when active and a running event count.

## Build & test

```
mvn test
```

Requires JDK 22+ (built on JDK 25). The pure-logic tests (parser, state machine via a virtual clock)
run anywhere; the native and locked-file tests run on Windows only. Add
`--enable-native-access=ALL-UNNAMED` when running outside Surefire to silence the restricted-method
warning.

## Notes / decisions

- An in-tree rename surfaces as a single `RENAMED(old → new)` after the new name settles.
- JPG+ARW camera pairs arrive as two independent files → two independent `READY` events; pair them
  downstream by basename if needed.
- Buffer is 64 KB per watched root; on kernel buffer overflow an `OVERFLOW` event tells you to rescan.
- Paths use the `\\?\` long-path prefix internally (supports trees deeper than `MAX_PATH`).

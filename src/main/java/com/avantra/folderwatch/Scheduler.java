package com.avantra.folderwatch;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Minimal delayed-task abstraction. Injectable so {@link StableFileWatcher}'s timing can be driven
 * deterministically in tests (see the test {@code ManualScheduler}) instead of with real sleeps.
 */
public interface Scheduler {

    /** A handle to a scheduled task that has not yet run. */
    interface Cancellable {
        void cancel();
    }

    Cancellable schedule(Runnable task, Duration delay);

    /** Release any underlying resources (thread pool). No-op for schedulers that own none. */
    default void shutdown() {
    }

    /** A real scheduler backed by a single-threaded {@link ScheduledExecutorService}. */
    static Scheduler systemScheduler() {
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "folderwatch-settle");
            t.setDaemon(true);
            return t;
        });
        return new Scheduler() {
            @Override
            public Cancellable schedule(Runnable task, Duration delay) {
                ScheduledFuture<?> f = exec.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
                return () -> f.cancel(false);
            }

            @Override
            public void shutdown() {
                exec.shutdownNow();
            }
        };
    }
}

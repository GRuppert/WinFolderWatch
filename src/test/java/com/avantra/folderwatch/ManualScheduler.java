package com.avantra.folderwatch;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Deterministic {@link Scheduler} for tests. Tasks fire only when virtual time is advanced via
 * {@link #advance}, so {@link StableFileWatcher}'s timing can be tested without real sleeps.
 *
 * <p>Tasks scheduled during a task's execution (e.g. a backoff continuation) are honoured within
 * the same {@link #advance} call if they fall due before the target time, preserving causal order.
 */
final class ManualScheduler implements Scheduler {

    private static final class Task {
        final long dueAtMillis;
        final Runnable runnable;
        boolean cancelled;

        Task(long dueAtMillis, Runnable runnable) {
            this.dueAtMillis = dueAtMillis;
            this.runnable = runnable;
        }
    }

    private final List<Task> tasks = new ArrayList<>();
    private long nowMillis = 0;

    @Override
    public Cancellable schedule(Runnable task, Duration delay) {
        Task t = new Task(nowMillis + delay.toMillis(), task);
        tasks.add(t);
        return () -> {
            t.cancelled = true;
            tasks.remove(t);
        };
    }

    /** Advance virtual time by {@code delta}, firing every task that comes due, in due order. */
    void advance(Duration delta) {
        long target = nowMillis + delta.toMillis();
        while (true) {
            Task next = tasks.stream()
                    .filter(t -> !t.cancelled && t.dueAtMillis <= target)
                    .min(Comparator.comparingLong(t -> t.dueAtMillis))
                    .orElse(null);
            if (next == null) {
                break;
            }
            nowMillis = next.dueAtMillis;
            tasks.remove(next);
            next.runnable.run();
        }
        nowMillis = target;
    }

    int pendingTasks() {
        return tasks.size();
    }
}

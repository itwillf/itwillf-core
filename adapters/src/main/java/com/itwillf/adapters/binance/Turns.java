package com.itwillf.adapters.binance;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets the threads that work for one slot take turns: message callbacks, timers and pair list
 * changes. A turn may last long, because the listener may block, so the timer thread never takes
 * one itself.
 */
final class Turns {

    private final ScheduledExecutorService timers;
    private final Executor workers;
    /** Fair, so that a busy stream cannot keep a timer waiting. */
    private final ReentrantLock lock = new ReentrantLock(true);
    private volatile boolean closed;

    Turns(ScheduledExecutorService timers, Executor workers) {
        this.timers = timers;
        this.workers = workers;
    }

    /** Runs the task in this thread as soon as it is its turn. */
    void take(Runnable task) {
        lock.lock();
        try {
            if (!closed) {
                task.run();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Runs the task in another thread. */
    void later(Runnable task) {
        workers.execute(() -> take(task));
    }

    /** Runs the task in another thread after a delay. Call {@code cancel} in a turn. */
    Timer after(Duration delay, Runnable task) {
        Timer timer = new Timer(task);
        timer.scheduled = timers.schedule(() -> later(timer), delay.toNanos(), TimeUnit.NANOSECONDS);
        return timer;
    }

    /** Runs the task in another thread after a delay, whoever has the turn then. */
    void afterWithoutTurn(Duration delay, Runnable task) {
        timers.schedule(() -> workers.execute(task), delay.toNanos(), TimeUnit.NANOSECONDS);
    }

    /** Starts no further turn, and lets the present one see that it is over. */
    void close() {
        closed = true;
    }

    boolean isClosed() {
        return closed;
    }

    /** Whether the caller is in a turn. */
    boolean isMine() {
        return lock.isHeldByCurrentThread();
    }

    /** Whether the last turn ended in time. True if that turn is the caller's own. */
    boolean awaitEnd(long nanos) throws InterruptedException {
        if (!lock.tryLock(nanos, TimeUnit.NANOSECONDS)) {
            return false;
        }
        lock.unlock();
        return true;
    }

    static final class Timer implements Runnable {
        private final Runnable task;
        private Future<?> scheduled;
        private boolean cancelled;

        private Timer(Runnable task) {
            this.task = task;
        }

        /** After this the task does not run, even if its time has come and it waits for its turn. */
        void cancel() {
            cancelled = true;
            scheduled.cancel(false); // So that what the task refers to can be freed.
        }

        @Override
        public void run() {
            if (!cancelled) {
                task.run();
            }
        }
    }
}

package com.itwillf.adapters.common;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.LongSupplier;

/**
 * The request weight that may be used in any minute. Those who wait for it are served in the order
 * in which they came, so that small requests cannot starve a large one. Thread-safe.
 */
public final class RequestBudget {

    private static final long MINUTE_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long LOOK_AGAIN_MS = 50;

    private record Taken(long atNanos, int weight) {}

    private final int perMinute;
    private final LongSupplier nanoTime;

    // Guarded by this.
    private final Queue<Taken> lastMinute = new ArrayDeque<>();
    private final Queue<Object> waiting = new ArrayDeque<>();
    private int used;
    private long blockedUntilNanos;
    private boolean closed;

    public RequestBudget(int perMinute, LongSupplier nanoTime) {
        this.perMinute = perMinute;
        this.nanoTime = nanoTime;
        this.blockedUntilNanos = nanoTime.getAsLong();
    }

    /**
     * Waits until the weight is free.
     *
     * @throws InterruptedException if interrupted, or once the budget is closed
     */
    public synchronized void take(int weight) throws InterruptedException {
        if (weight > perMinute) {
            throw new IllegalArgumentException("weight " + weight + " is above " + perMinute + " a minute");
        }
        Object turn = new Object();
        waiting.add(turn);
        try {
            while (true) {
                if (closed) {
                    throw new InterruptedException("closed");
                }
                long now = nanoTime.getAsLong();
                while (!lastMinute.isEmpty() && now - lastMinute.peek().atNanos() >= MINUTE_NANOS) {
                    used -= lastMinute.remove().weight();
                }
                if (waiting.peek() == turn && now - blockedUntilNanos >= 0 && used + weight <= perMinute) {
                    lastMinute.add(new Taken(now, weight));
                    used += weight;
                    return;
                }
                wait(LOOK_AGAIN_MS);
            }
        } finally {
            waiting.remove(turn);
            notifyAll();
        }
    }

    /** Nothing passes for this long. For after a 429 or 418. */
    public synchronized void blockedFor(Duration time) {
        long until = nanoTime.getAsLong() + time.toNanos();
        if (until - blockedUntilNanos > 0) {
            blockedUntilNanos = until;
        }
    }

    /** Ends every wait, now and later. */
    public synchronized void close() {
        closed = true;
        notifyAll();
    }
}

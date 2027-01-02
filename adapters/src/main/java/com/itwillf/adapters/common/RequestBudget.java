package com.itwillf.adapters.common;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Queue;
import java.util.function.LongSupplier;

/**
 * The request weight that may be used in any minute, and in any 5 seconds. Those who wait for it are
 * served in the order in which they came, so that small requests cannot starve a large one.
 * Thread-safe.
 */
public final class RequestBudget {

    private static final long MINUTE_NANOS = Duration.ofMinutes(1).toNanos();
    private static final long BURST_NANOS = Duration.ofSeconds(5).toNanos();
    private static final long LOOK_AGAIN_MS = 50;

    private record Taken(long atNanos, int weight) {}

    private final int perMinute;
    private final int perBurst;
    private final LongSupplier nanoTime;

    // Guarded by this.
    private final Deque<Taken> lastMinute = new ArrayDeque<>();
    private final Queue<Object> waiting = new ArrayDeque<>();
    private int used;
    private long blockedUntilNanos;
    private boolean closed;

    public RequestBudget(int perMinute, LongSupplier nanoTime) {
        this(perMinute, perMinute, nanoTime);
    }

    /** {@code perBurst} is the most weight in any 5 seconds. */
    public RequestBudget(int perMinute, int perBurst, LongSupplier nanoTime) {
        this.perMinute = perMinute;
        this.perBurst = perBurst;
        this.nanoTime = nanoTime;
        this.blockedUntilNanos = nanoTime.getAsLong();
    }

    /**
     * Waits until the weight is free.
     *
     * @throws InterruptedException if interrupted, or once the budget is closed
     */
    public synchronized void take(int weight) throws InterruptedException {
        if (weight > Math.min(perMinute, perBurst)) {
            throw new IllegalArgumentException("weight " + weight + " is above " + perMinute + " a minute or "
                    + perBurst + " in 5 s");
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
                if (waiting.peek() == turn && now - blockedUntilNanos >= 0 && used + weight <= perMinute
                        && usedInBurst(now) + weight <= perBurst) {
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

    private int usedInBurst(long now) {
        if (perBurst >= perMinute) {
            return 0; // The minute is the narrower limit.
        }
        int weight = 0;
        for (Iterator<Taken> newest = lastMinute.descendingIterator(); newest.hasNext(); ) {
            Taken taken = newest.next();
            if (now - taken.atNanos() >= BURST_NANOS) {
                break;
            }
            weight += taken.weight();
        }
        return weight;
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

package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Lets the detection of all exchanges begin together, with one takeover of publishing. The first
 * exchange that is prepared waits for the others, because names and events need all of them, and the
 * page would call the missing one down. But it does not wait for long: one that cannot be reached
 * must not hold up the rest. It joins in when it is prepared.
 */
public final class SharedStart {

    private final Set<String> exchanges;
    private final Duration patience;
    private final Supplier<Resumed> takeover;

    // Guarded by this.
    /** Those that wait for their turn, in the order in which they came. */
    private final Set<String> prepared = new LinkedHashSet<>();
    /** When the first one stops waiting for the others. Null until there is one. */
    private Long deadline;
    /** Whether one of them is taking over right now. */
    private boolean takingOver;
    private boolean begun;

    /**
     * @param patience how long the first one waits for the others
     * @param takeover claims the store and returns what to go on with
     */
    public SharedStart(Set<String> exchanges, Duration patience, Supplier<Resumed> takeover) {
        this.exchanges = Set.copyOf(exchanges);
        this.patience = requireNonNull(patience, "patience");
        this.takeover = requireNonNull(takeover, "takeover");
    }

    /**
     * Blocks until it was this exchange's turn. Only the first gets events and links, and the others
     * come after it is done with them.
     *
     * <p>If the takeover fails, this throws what it threw. Call it again then; until that, another
     * exchange may be the first. What {@code evaluate} throws also gets out, but then it is over all
     * the same: nobody gets the events again.
     */
    public void begin(String exchange, Consumer<Resumed> evaluate) throws InterruptedException {
        if (isFirst(exchange)) {
            boolean taken = false;
            try {
                Resumed resumed = takeover.get();
                taken = true;
                evaluate.accept(resumed);
            } finally {
                tookOver(exchange, taken);
            }
        } else {
            evaluate.accept(Resumed.NOTHING);
        }
    }

    /** Waits until this one is to take over, or another one has. */
    private synchronized boolean isFirst(String exchange) throws InterruptedException {
        if (deadline == null) {
            deadline = System.nanoTime() + patience.toNanos();
        }
        prepared.add(exchange);
        notifyAll();
        try {
            while (!begun) {
                long leftMs = Math.ceilDiv(deadline - System.nanoTime(), 1_000_000);
                boolean complete = prepared.containsAll(exchanges) || leftMs <= 0;
                if (complete && !takingOver && prepared.iterator().next().equals(exchange)) {
                    takingOver = true;
                    return true;
                }
                wait(complete ? 0 : leftMs);
            }
            return false;
        } catch (InterruptedException e) {
            prepared.remove(exchange);
            notifyAll();
            throw e;
        }
    }

    private synchronized void tookOver(String exchange, boolean done) {
        takingOver = false;
        begun = done;
        if (!done) {
            prepared.remove(exchange);
        }
        notifyAll();
    }
}

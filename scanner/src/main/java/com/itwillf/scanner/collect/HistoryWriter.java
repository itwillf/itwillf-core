package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.BarChunk;
import com.itwillf.scanner.detect.Failures;
import com.itwillf.store.BarStore;
import com.itwillf.store.StoreException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes blocks to the database on a thread of its own, oldest first, and retries while the
 * database is down.
 */
final class HistoryWriter implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HistoryWriter.class);

    /** An hour of an exchange. {@link BarStore#rollUp} takes in minutes that are up to 2 hours late, no more. */
    private static final int MAX_WAITING = 60;
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(3);

    private final BarStore store;
    private final Duration retryDelay;
    private final AtomicLong bytes = new AtomicLong();
    private final Thread thread;

    // Guarded by waiting.
    /** The first one may be on its way to the database. */
    private final Deque<BarChunk> waiting = new ArrayDeque<>();
    private boolean closing;
    private boolean abandoned;

    HistoryWriter(BarStore store, Duration retryDelay) {
        this.store = requireNonNull(store, "store");
        this.retryDelay = requireNonNull(retryDelay, "retryDelay");
        thread = Thread.ofPlatform().name("history-writer").daemon().start(this::run);
    }

    /** Never blocks. If an hour of the exchange is waiting already, its oldest block is dropped. */
    void add(BarChunk chunk) {
        BarChunk dropped = null;
        boolean late;
        synchronized (waiting) {
            late = closing;
            if (!late) {
                List<BarChunk> same = waiting.stream()
                        .filter(other -> other.exchange().equals(chunk.exchange())).toList();
                if (same.size() == MAX_WAITING) {
                    dropped = same.getFirst();
                    waiting.remove(dropped);
                }
                waiting.addLast(chunk);
                waiting.notifyAll();
            }
        }
        if (late) {
            log.warn("Dropping {}: the writer is closed", chunk);
        } else if (dropped != null) {
            log.warn("Dropping {}: {} newer blocks are waiting for the database", dropped, MAX_WAITING);
        }
    }

    int waiting() {
        synchronized (waiting) {
            return waiting.size();
        }
    }

    /** The compressed size of what was written since the last call. */
    long takeBytes() {
        return bytes.getAndSet(0);
    }

    private void run() {
        boolean failing = false;
        try {
            for (BarChunk chunk = next(); chunk != null; chunk = next()) {
                try {
                    bytes.addAndGet(store.put(chunk));
                    remove(chunk);
                    if (failing) {
                        failing = false;
                        log.info("Storing price history again");
                    }
                } catch (StoreException | Error e) {
                    if (!failing) {
                        failing = true;
                        log.warn("Cannot store price history, retrying every {} ms: {}",
                                retryDelay.toMillis(), Failures.describe(e), StoreException.traceOf(e));
                    }
                    pause();
                } catch (RuntimeException e) {
                    // The stored block it belongs to is damaged. Trying again would not help.
                    log.error("Dropping {}: it cannot be stored", chunk, e);
                    remove(chunk);
                }
            }
        } catch (InterruptedException e) {
            // Closed, and out of time.
        }
    }

    /** Waits for a block. Null once there is nothing left to do. */
    private BarChunk next() throws InterruptedException {
        synchronized (waiting) {
            while (waiting.isEmpty() && !closing) {
                waiting.wait();
            }
            return abandoned ? null : waiting.peekFirst();
        }
    }

    private void remove(BarChunk chunk) {
        synchronized (waiting) {
            // Unless it was dropped in the meantime.
            if (waiting.peekFirst() == chunk) {
                waiting.removeFirst();
            }
        }
    }

    /** Ends early when a block comes or the writer closes, which does no harm. */
    private void pause() throws InterruptedException {
        synchronized (waiting) {
            if (!abandoned) {
                waiting.wait(Math.max(1, retryDelay.toMillis()));
            }
        }
    }

    /** Takes up to 3 s for what is left. */
    @Override
    public void close() {
        synchronized (waiting) {
            closing = true;
            waiting.notifyAll();
        }
        try {
            if (thread.join(CLOSE_LIMIT)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int left;
        synchronized (waiting) {
            abandoned = true;
            left = waiting.size();
        }
        thread.interrupt();
        log.warn("Closing with {} blocks of price history not stored", left);
    }
}

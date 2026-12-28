package com.itwillf.scanner.collect;

import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * The way from other threads to that of the {@link MarketLoop}, in order and with bounded room.
 *
 * <p>When it is full, trades are lost and everything that says what is known waits. A loss travels
 * with the next message of its connection that fits. Only such a message can close seconds, so the
 * lost trades are marked as missing before their seconds close, and after the coverage that was
 * queued before them.
 */
final class MarketQueue {

    private static final int NO_CONNECTION = -1;
    private static final long PUT_NANOS = Duration.ofMillis(100).toNanos();

    sealed interface Message {
        int connection();
    }

    record Covered(int connection, Set<Instrument> pairs, long fromMs) implements Message {
    }

    record Dropped(int connection, Set<String> symbols) implements Message {
    }

    record Traded(int connection, Trade trade, long receivedMs) implements Message {
    }

    record Alive(int connection, long receivedMs) implements Message {
    }

    record GapReported(int connection, Gap gap) implements Message {
    }

    record Connected(ConnectionState state) implements Message {

        @Override
        public int connection() {
            return state.connection();
        }
    }

    /** Runs in its turn. Belongs to no connection. */
    record Work(Runnable work) implements Message {

        @Override
        public int connection() {
            return NO_CONNECTION;
        }
    }

    /** A message that is the first to fit the queue after a loss on its connection. */
    record AfterLoss(int connection, Loss loss, Message message) implements Message {
    }

    /** The exchange times of lost trades, from the lowest to the highest. */
    record Loss(long fromMs, long toMs) {

        /** Goes by the arrival if the trade's own time is one that {@link SecondBars} ignores. */
        static Loss of(Trade trade, long receivedMs) {
            long ms = trade.timeMs() - receivedMs > SecondBars.MAX_AHEAD_MS ? receivedMs : trade.timeMs();
            return new Loss(ms, ms);
        }

        Loss and(Loss other) {
            return new Loss(Math.min(fromMs, other.fromMs), Math.max(toMs, other.toMs));
        }
    }

    private final BlockingQueue<Message> queue;
    /** Losses that no message has carried into the queue yet, by connection. */
    private final ConcurrentMap<Integer, Loss> losses = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private volatile boolean abandoned;

    MarketQueue(int size) {
        queue = new ArrayBlockingQueue<>(size);
    }

    /** Never waits. Returns false if the trade is lost. */
    boolean offer(Traded traded) {
        if (closed || offerWithLoss(traded)) {
            return true;
        }
        losses.merge(traded.connection(), Loss.of(traded.trade(), traded.receivedMs()), Loss::and);
        return false;
    }

    /** Skipped if the queue is full: the seconds close a little later then. */
    void offer(Alive alive) {
        if (!closed) {
            offerWithLoss(alive);
        }
    }

    private boolean offerWithLoss(Message message) {
        Loss loss = losses.get(message.connection());
        if (!queue.offer(withLoss(message, loss))) {
            return false;
        }
        if (loss != null) {
            losses.remove(message.connection());
        }
        return true;
    }

    /**
     * Waits for room, even if interrupted, as the adapter does when it closes: a gap that is
     * dropped would leave incomplete seconds known.
     */
    void put(Message message) {
        if (closed) {
            return;
        }
        Loss loss = losses.get(message.connection());
        Message whole = withLoss(message, loss);
        boolean interrupted = false;
        boolean queued = false;
        while (!queued && !abandoned) {
            try {
                queued = queue.offer(whole, PUT_NANOS, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (queued && loss != null) {
            losses.remove(message.connection());
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Message withLoss(Message message, Loss loss) {
        return loss == null ? message : new AfterLoss(message.connection(), loss, message);
    }

    /** The next message, or null if there is none now. */
    Message poll() {
        return queue.poll();
    }

    int size() {
        return queue.size();
    }

    /** What is still to be marked as missing once every message is handled. */
    Map<Integer, Loss> lossesLeft() {
        return losses;
    }

    /** Ignores what comes from now on. What is queued stays. */
    void close() {
        closed = true;
    }

    boolean isClosed() {
        return closed;
    }

    /** Nobody takes messages any more, so nobody may wait for room. */
    void abandon() {
        abandoned = true;
    }
}

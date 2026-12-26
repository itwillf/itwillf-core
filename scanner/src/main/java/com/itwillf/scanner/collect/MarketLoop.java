package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarRecorder;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes the messages of one exchange from the adapter's threads through a bounded queue to the one
 * thread that owns its bars.
 *
 * <p>When the queue is full, trades are lost and everything that says what is known waits. A loss
 * travels with the next message of its connection that fits. Only such a message can close seconds,
 * so the lost trades are marked as missing before their seconds close, and after the coverage that
 * was queued before them.
 */
final class MarketLoop implements MarketListener, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MarketLoop.class);

    private static final long SECOND_MS = 1_000;
    private static final long TICK_NANOS = Duration.ofMillis(200).toNanos();
    /** Waking up for every single message would cost more CPU than handling it. */
    private static final long REST_NANOS = Duration.ofMillis(20).toNanos();
    private static final long PUT_NANOS = Duration.ofMillis(100).toNanos();
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(3);
    private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    /**
     * What happened since the last call of {@link #takeCounts}; pairs and delay are as of now.
     *
     * @param pairs               pairs that were covered and not dropped since, gap or not
     * @param tradesPerSecondPeak trades in the busiest second, by arrival
     * @param delayMs             of the connection that runs furthest behind; -1 before any trade
     * @param late                trades that came after their second had closed
     * @param gaps                reported by the adapter or caused by lost trades
     * @param lost                trades that did not fit the queue
     */
    record Counts(int pairs, long trades, int tradesPerSecondPeak, long delayMs, long late,
                  long gaps, long lost, int queueMax) {
    }

    private sealed interface Message {
        int connection();
    }

    private record Covered(int connection, Set<Instrument> pairs, long fromMs) implements Message {
    }

    private record Dropped(int connection, Set<String> symbols) implements Message {
    }

    private record Traded(int connection, Trade trade, long receivedMs) implements Message {
    }

    private record Alive(int connection, long receivedMs) implements Message {
    }

    private record GapReported(int connection, Gap gap) implements Message {
    }

    /** A message that is the first to fit the queue after a loss on its connection. */
    private record AfterLoss(int connection, Loss loss, Message message) implements Message {
    }

    /** The exchange times of lost trades, from the lowest to the highest. */
    private record Loss(long fromMs, long toMs) {

        /** Goes by the arrival if the trade's own time is one that {@link SecondBars} ignores. */
        static Loss of(Trade trade, long receivedMs) {
            long ms = trade.timeMs() - receivedMs > SecondBars.MAX_AHEAD_MS ? receivedMs : trade.timeMs();
            return new Loss(ms, ms);
        }

        Loss and(Loss other) {
            return new Loss(Math.min(fromMs, other.fromMs), Math.max(toMs, other.toMs));
        }
    }

    private final String exchange;
    private final Clock clock;
    private final BlockingQueue<Message> queue;
    /** Losses that no message has carried into the queue yet, by connection. */
    private final ConcurrentMap<Integer, Loss> losses = new ConcurrentHashMap<>();

    private final AtomicLong trades = new AtomicLong();
    private final AtomicInteger peak = new AtomicInteger();
    private final AtomicLong late = new AtomicLong();
    private final AtomicLong gaps = new AtomicLong();
    private final AtomicLong lost = new AtomicLong();
    private final AtomicInteger queueMax = new AtomicInteger();
    private volatile int pairs;
    private volatile long delayMs = -1;

    // Used by the loop's thread only.
    private final SecondBars bars;
    private final BarRecorder recorder;
    private final Map<Integer, Set<String>> watched = new HashMap<>();
    private final Map<Integer, Gap> lastLoss = new HashMap<>();
    private long busySecond;
    private int tradesThisSecond;
    private long lateSeen;
    private int unloggedErrors;
    private long errorLoggedAt = System.nanoTime() - LOG_INTERVAL_NANOS;

    private Thread thread; // guarded by this
    private volatile boolean closing;
    private volatile boolean ended;

    /** {@code done} is called on the loop's thread, so it must not block. */
    MarketLoop(String exchange, int queueSize, Consumer<BarChunk> done, Clock clock) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.clock = requireNonNull(clock, "clock");
        queue = new ArrayBlockingQueue<>(queueSize);
        recorder = new BarRecorder(exchange, done);
        bars = new SecondBars(exchange, recorder);
    }

    synchronized void start() {
        if (thread != null || closing) {
            throw new IllegalStateException("already started or closed");
        }
        thread = Thread.ofPlatform().name("market-loop-" + exchange).daemon().start(this::run);
    }

    // The adapter's threads

    @Override
    public void onCovered(int connection, Set<Instrument> pairs, long fromMs) {
        put(new Covered(connection, pairs, fromMs));
    }

    @Override
    public void onDropped(int connection, Set<String> symbols) {
        put(new Dropped(connection, symbols));
    }

    @Override
    public void onTrade(int connection, Trade trade, long receivedMs) {
        if (!closing && !offer(new Traded(connection, trade, receivedMs))) {
            lost.incrementAndGet();
            losses.merge(connection, Loss.of(trade, receivedMs), Loss::and);
        }
    }

    /** Skipped if the queue is full: the seconds close a little later then. */
    @Override
    public void onAlive(int connection, long receivedMs) {
        if (!closing) {
            offer(new Alive(connection, receivedMs));
        }
    }

    @Override
    public void onGap(int connection, Gap gap) {
        put(new GapReported(connection, gap));
    }

    /** Changes no bars: what a lost connection means for them comes as a gap. */
    @Override
    public void onConnection(ConnectionState state) {
        log.info("Connection {} to {} is {}", state.connection(), state.exchange(), state.up() ? "up" : "down");
    }

    private boolean offer(Message message) {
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
    private void put(Message message) {
        if (closing) {
            return;
        }
        Loss loss = losses.get(message.connection());
        Message whole = withLoss(message, loss);
        boolean interrupted = false;
        boolean queued = false;
        while (!queued && !ended) {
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

    // The loop's thread

    /** Nothing thrown may end it, not even an {@link Error}, or collecting would stop unnoticed. */
    private void run() {
        try {
            long nextTick = System.nanoTime();
            while (true) {
                long untilTick = nextTick - System.nanoTime();
                if (untilTick <= 0) {
                    safely(null, this::tick);
                    untilTick = TICK_NANOS;
                    nextTick = System.nanoTime() + TICK_NANOS;
                }
                int waiting = queue.size();
                if (waiting > queueMax.get()) {
                    queueMax.accumulateAndGet(waiting, Math::max);
                }
                Message message = queue.poll();
                if (message != null) {
                    handle(message);
                } else if (closing) {
                    break;
                } else {
                    try {
                        TimeUnit.NANOSECONDS.sleep(Math.min(untilTick, REST_NANOS));
                    } catch (InterruptedException e) {
                        // Nobody interrupts it to end it. Go on.
                    }
                }
            }
            losses.forEach((connection, loss) -> safely(null, () -> missing(connection, loss)));
            safely(null, recorder::flush);
        } finally {
            ended = true;
        }
    }

    private void tick() {
        bars.advance(clock.millis());
        int count = 0;
        long worst = -1;
        for (Map.Entry<Integer, Set<String>> connection : watched.entrySet()) {
            count += connection.getValue().size();
            worst = Math.max(worst, bars.delayMs(connection.getKey()).orElse(-1));
        }
        pairs = count;
        delayMs = worst;
        late.addAndGet(bars.lateTrades() - lateSeen);
        lateSeen = bars.lateTrades();
    }

    private void handle(Message message) {
        if (message instanceof AfterLoss after) {
            safely(null, () -> missing(after.connection(), after.loss()));
            handle(after.message());
        } else {
            safely(message, () -> apply(message));
        }
    }

    private void apply(Message message) {
        switch (message) {
            case Traded traded -> {
                count(traded.receivedMs());
                bars.trade(traded.connection(), traded.trade(), traded.receivedMs());
            }
            case Alive alive -> bars.alive(alive.connection(), alive.receivedMs());
            case Covered covered -> {
                Set<String> symbols = new HashSet<>(watched.getOrDefault(covered.connection(), Set.of()));
                covered.pairs().forEach(pair -> symbols.add(pair.symbol()));
                watch(covered.connection(), symbols);
                bars.covered(covered.connection(), covered.pairs(), covered.fromMs());
            }
            case Dropped dropped -> {
                Set<String> symbols = new HashSet<>(watched.getOrDefault(dropped.connection(), Set.of()));
                symbols.removeAll(dropped.symbols());
                watch(dropped.connection(), symbols);
                bars.dropped(dropped.connection(), dropped.symbols());
            }
            case GapReported reported -> {
                gaps.incrementAndGet();
                bars.gap(reported.connection(), reported.gap());
            }
            case AfterLoss after -> throw new IllegalArgumentException("still wrapped: " + after);
        }
    }

    private void watch(int connection, Set<String> symbols) {
        watched.put(connection, Set.copyOf(symbols));
        lastLoss.remove(connection);
    }

    private void count(long receivedMs) {
        trades.incrementAndGet();
        long second = Math.floorDiv(receivedMs, SECOND_MS);
        // The connections take turns, so the second before may still get a few.
        if (second > busySecond || second < busySecond - 1) {
            busySecond = second;
            tradesThisSecond = 0;
        }
        tradesThisSecond++;
        if (tradesThisSecond > peak.get()) {
            peak.accumulateAndGet(tradesThisSecond, Math::max);
        }
    }

    /**
     * Every pair of the connection is unknown for as long as trades were lost. In whole seconds and
     * once for each, because a queue that stays full can lose trades thousands of times a second.
     */
    private void missing(int connection, Loss loss) {
        Set<String> symbols = watched.getOrDefault(connection, Set.of());
        if (symbols.isEmpty()) {
            return; // Nothing is known there anyway.
        }
        Gap gap = new Gap(exchange, symbols, startOfSecond(loss.fromMs()),
                startOfSecond(loss.toMs()) + SECOND_MS - 1);
        if (!gap.equals(lastLoss.put(connection, gap))) {
            gaps.incrementAndGet();
            bars.gap(connection, gap);
        }
    }

    private static long startOfSecond(long ms) {
        return Math.floorDiv(ms, SECOND_MS) * SECOND_MS;
    }

    /** {@code message} is what the work is about, or null. */
    private void safely(Message message, Runnable work) {
        try {
            work.run();
        } catch (Throwable e) {
            try {
                if (message instanceof Traded traded) {
                    // It may not be in the bars, so its second is not known.
                    missing(traded.connection(), Loss.of(traded.trade(), traded.receivedMs()));
                }
                logSometimes(e);
            } catch (Throwable again) {
                // Out of memory, most likely. Go on.
            }
        }
    }

    /** At most once a minute, because every message may cause it. */
    private void logSometimes(Throwable e) {
        long now = System.nanoTime();
        if (now - errorLoggedAt < LOG_INTERVAL_NANOS) {
            unloggedErrors++;
            return;
        }
        log.error("Could not handle a message of {} ({} more since the last report)", exchange, unloggedErrors, e);
        errorLoggedAt = now;
        unloggedErrors = 0;
    }

    // Any thread

    /** For one caller, because it starts the counts again. */
    Counts takeCounts() {
        return new Counts(pairs, trades.getAndSet(0), peak.getAndSet(0), delayMs, late.getAndSet(0),
                gaps.getAndSet(0), lost.getAndSet(0), queueMax.getAndSet(0));
    }

    /**
     * Handles what is queued, then hands over the unfinished minutes. Close the adapter first: what
     * comes after this call is ignored.
     */
    @Override
    public synchronized void close() {
        closing = true;
        if (thread == null) {
            ended = true;
            return;
        }
        try {
            if (!thread.join(CLOSE_LIMIT)) {
                log.warn("The market loop did not finish in {} s; its last minute may be lost",
                        CLOSE_LIMIT.toSeconds());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarRecorder;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import com.itwillf.scanner.collect.MarketQueue.AfterLoss;
import com.itwillf.scanner.collect.MarketQueue.Alive;
import com.itwillf.scanner.collect.MarketQueue.Connected;
import com.itwillf.scanner.collect.MarketQueue.Covered;
import com.itwillf.scanner.collect.MarketQueue.Dropped;
import com.itwillf.scanner.collect.MarketQueue.GapReported;
import com.itwillf.scanner.collect.MarketQueue.Loss;
import com.itwillf.scanner.collect.MarketQueue.Message;
import com.itwillf.scanner.collect.MarketQueue.Traded;
import com.itwillf.scanner.collect.MarketQueue.Work;
import com.itwillf.scanner.detect.Coverage;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes the messages of one exchange from the adapter's threads through a {@link MarketQueue} to the
 * one thread that owns its bars, and everything that is made from them.
 */
final class MarketLoop implements MarketListener, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MarketLoop.class);

    private static final long SECOND_MS = 1_000;
    private static final long TICK_NANOS = Duration.ofMillis(200).toNanos();
    /** Waking up for every single message would cost more CPU than handling it. */
    private static final long REST_NANOS = Duration.ofMillis(20).toNanos();
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(3);
    private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    /** A connection this far behind is logged, and again once it is less than a second behind. */
    private static final long BEHIND_MS = 5_000;
    private static final long CAUGHT_UP_MS = 1_000;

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

    private final String exchange;
    private final Clock clock;
    private final MarketQueue queue;
    private final Coverage coverage = new Coverage();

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
    /** The connections that run behind, and the furthest that each of them was. */
    private final Map<Integer, Long> behind = new HashMap<>();
    private long busySecond;
    private int tradesThisSecond;
    private long lateSeen;
    private int unloggedErrors;
    private long errorLoggedAt = System.nanoTime() - LOG_INTERVAL_NANOS;

    private Thread thread; // guarded by this

    /**
     * {@code watch} and {@code done} are called on the loop's thread, so they must not block.
     *
     * @param watch receives every second
     * @param done  receives every finished minute
     */
    MarketLoop(String exchange, int queueSize, BarSink watch, Consumer<BarChunk> done, Clock clock) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.clock = requireNonNull(clock, "clock");
        queue = new MarketQueue(queueSize);
        recorder = new BarRecorder(exchange, done);
        bars = new SecondBars(exchange, sink(recorder, coverage, watch));
    }

    private static BarSink sink(BarRecorder recorder, Coverage coverage, BarSink watch) {
        requireNonNull(watch, "watch");
        return new BarSink() {
            @Override
            public void closed(ClosedSecond second) {
                coverage.closed(second);
                try {
                    recorder.closed(second);
                } finally {
                    watch.closed(second);
                }
            }

            @Override
            public void unknown(Instrument pair, long startMs) {
                recorder.unknown(pair, startMs);
                watch.unknown(pair, startMs);
            }
        };
    }

    synchronized void start() {
        if (thread != null || queue.isClosed()) {
            throw new IllegalStateException("already started or closed");
        }
        thread = Thread.ofPlatform().name("market-loop-" + exchange).daemon().start(this::run);
    }

    // Other threads

    @Override
    public void onCovered(int connection, Set<Instrument> pairs, long fromMs) {
        queue.put(new Covered(connection, pairs, fromMs));
    }

    @Override
    public void onDropped(int connection, Set<String> symbols) {
        queue.put(new Dropped(connection, symbols));
    }

    @Override
    public void onTrade(int connection, Trade trade, long receivedMs) {
        if (!queue.offer(new Traded(connection, trade, receivedMs))) {
            lost.incrementAndGet();
        }
    }

    @Override
    public void onAlive(int connection, long receivedMs) {
        queue.offer(new Alive(connection, receivedMs));
    }

    @Override
    public void onGap(int connection, Gap gap) {
        queue.put(new GapReported(connection, gap));
    }

    /** Changes no bars: what a lost connection means for them comes as a gap. */
    @Override
    public void onConnection(ConnectionState state) {
        log.info("Connection {} to {} is {}", state.connection(), state.exchange(), state.up() ? "up" : "down");
        queue.put(new Connected(state));
    }

    /**
     * Runs the work on the loop's thread, in its turn. Waits for room in the queue as a gap does,
     * and drops the work once the loop is closed.
     */
    void execute(Runnable work) {
        queue.put(new Work(work));
    }

    /** Which pairs are delivered. Of all messages, those before the ones that wait in the queue. */
    Coverage coverage() {
        return coverage;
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
                } else if (queue.isClosed()) {
                    break;
                } else {
                    try {
                        TimeUnit.NANOSECONDS.sleep(Math.min(untilTick, REST_NANOS));
                    } catch (InterruptedException e) {
                        // Nobody interrupts it to end it. Go on.
                    }
                }
            }
            queue.lossesLeft().forEach((connection, loss) -> safely(null, () -> missing(connection, loss)));
            safely(null, recorder::flush);
        } finally {
            queue.abandon();
        }
    }

    private void tick() {
        bars.advance(clock.millis());
        int count = 0;
        long worst = -1;
        for (Map.Entry<Integer, Set<String>> connection : watched.entrySet()) {
            count += connection.getValue().size();
            long delay = bars.delayMs(connection.getKey()).orElse(-1);
            worst = Math.max(worst, delay);
            logBehind(connection.getKey(), delay);
        }
        pairs = count;
        delayMs = worst;
        late.addAndGet(bars.lateTrades() - lateSeen);
        lateSeen = bars.lateTrades();
    }

    private void logBehind(int connection, long delay) {
        Long furthest = behind.get(connection);
        if (furthest == null && delay >= BEHIND_MS) {
            behind.put(connection, delay);
            log.warn("Connection {} to {} runs {} ms behind", connection, exchange, delay);
        } else if (furthest != null && delay < CAUGHT_UP_MS) {
            behind.remove(connection);
            log.info("Connection {} to {} has caught up. It ran up to {} ms behind", connection,
                    exchange, furthest);
        } else if (furthest != null && delay > furthest) {
            behind.put(connection, delay);
        }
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
            case Connected connected -> coverage.connected(connected.state());
            case Work work -> work.work().run();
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
        queue.close();
        if (thread == null) {
            queue.abandon();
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

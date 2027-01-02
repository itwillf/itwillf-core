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
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Takes the messages of all exchanges from the adapters' threads to the one thread that owns their
 * bars, and everything that is made from them. Each exchange has a {@link MarketQueue} of its own, and
 * they take turns, so that a flood on one neither loses trades of another nor holds them up for long.
 */
final class MarketLoop implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MarketLoop.class);

    private static final long SECOND_MS = 1_000;
    private static final long TICK_NANOS = Duration.ofMillis(200).toNanos();
    /** Waking up for every single message would cost more CPU than handling it. */
    private static final long REST_NANOS = Duration.ofMillis(20).toNanos();
    /** The messages of an exchange that are handled before it is the turn of the next. */
    private static final int TURN = 100;
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(3);
    private static final long LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    /** A connection this far behind is logged, and again once it is less than a second behind. */
    private static final long BEHIND_MS = 5_000;
    private static final long CAUGHT_UP_MS = 1_000;

    /**
     * What happened on one exchange since the last call of {@link #takeCounts}; pairs and delay are
     * as of now.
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

    private final Clock clock;
    private final BarSink watch;
    private final Map<String, Feed> feeds = new LinkedHashMap<>();
    /** Whether the loop waits for the next message or tick, so that a message has to wake it. */
    private volatile boolean asleep;
    private long nextTick; // used by the loop's thread only

    private volatile Thread thread; // written under this

    /**
     * {@code watch} and {@code done} are called on the loop's thread, so they must not block.
     *
     * @param queueSize of each exchange
     * @param watch     receives every second
     * @param done      receives every finished minute
     */
    MarketLoop(Collection<String> exchanges, int queueSize, BarSink watch, Consumer<BarChunk> done,
               Clock clock) {
        this.clock = requireNonNull(clock, "clock");
        this.watch = requireNonNull(watch, "watch");
        exchanges.forEach(exchange -> feeds.put(exchange, new Feed(exchange, queueSize, done)));
    }

    synchronized void start() {
        if (thread != null || isClosed()) {
            throw new IllegalStateException("already started or closed");
        }
        thread = Thread.ofPlatform().name("market-loop").daemon().start(this::run);
    }

    // Any thread

    /** Takes what this exchange's adapter delivers. */
    MarketListener feed(String exchange) {
        return get(exchange);
    }

    /** Which pairs are delivered. Of all messages, those before the ones that wait in the queue. */
    Coverage coverage(String exchange) {
        return get(exchange).coverage;
    }

    /**
     * Runs the work on the loop's thread, in its turn among the messages of this exchange. Waits for
     * room in the queue as a gap does, and drops the work once the loop is closed.
     */
    void execute(String exchange, Runnable work) {
        get(exchange).put(new Work(work));
    }

    /** For one caller, because it starts the counts again. */
    Counts takeCounts(String exchange) {
        return get(exchange).takeCounts();
    }

    private Feed get(String exchange) {
        Feed feed = feeds.get(exchange);
        if (feed == null) {
            throw new IllegalArgumentException("not collected: " + exchange);
        }
        return feed;
    }

    private boolean isClosed() {
        return feeds.values().stream().allMatch(feed -> feed.queue.isClosed());
    }

    /** To be called after a message was queued. */
    private void wake() {
        if (asleep) {
            LockSupport.unpark(thread);
        }
    }

    // The loop's thread

    private void run() {
        try {
            nextTick = System.nanoTime();
            while (true) {
                // Asked first, so that what was queued before the close is handled.
                boolean closed = isClosed();
                tickIfDue();
                boolean idle = true;
                for (Feed feed : feeds.values()) {
                    idle &= !feed.takeTurn();
                }
                if (idle) {
                    if (closed) {
                        break;
                    }
                    rest();
                }
            }
            feeds.values().forEach(Feed::finish);
        } finally {
            feeds.values().forEach(feed -> feed.queue.abandon());
        }
    }

    private void tickIfDue() {
        if (nextTick - System.nanoTime() <= 0) {
            feeds.values().forEach(feed -> feed.safely(null, feed::tick));
            nextTick = System.nanoTime() + TICK_NANOS;
        }
    }

    /**
     * Until the next tick at most. First lets messages gather for a moment, and then the next one
     * ends it at once.
     */
    private void rest() {
        try {
            TimeUnit.NANOSECONDS.sleep(Math.min(nextTick - System.nanoTime(), REST_NANOS));
        } catch (InterruptedException e) {
            // Nobody interrupts it to end it. Go on.
        }
        asleep = true;
        // Asked after that, so that a message either is seen here or wakes it.
        if (feeds.values().stream().allMatch(feed -> feed.queue.size() == 0) && !isClosed()) {
            LockSupport.parkNanos(this, nextTick - System.nanoTime());
        }
        asleep = false;
    }

    /** What one exchange has of its own. */
    private final class Feed implements MarketListener {

        private final String exchange;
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

        Feed(String exchange, int queueSize, Consumer<BarChunk> done) {
            this.exchange = requireNonNull(exchange, "exchange");
            queue = new MarketQueue(queueSize);
            recorder = new BarRecorder(exchange, done);
            bars = new SecondBars(exchange, sink(recorder, coverage, watch));
        }

        private static BarSink sink(BarRecorder recorder, Coverage coverage, BarSink watch) {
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

        // Other threads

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
            if (queue.offer(new Traded(connection, trade, receivedMs))) {
                wake();
            } else {
                lost.incrementAndGet();
            }
        }

        @Override
        public void onAlive(int connection, long receivedMs) {
            queue.offer(new Alive(connection, receivedMs));
            wake();
        }

        @Override
        public void onGap(int connection, Gap gap) {
            put(new GapReported(connection, gap));
        }

        /** Changes no bars: what a lost connection means for them comes as a gap. */
        @Override
        public void onConnection(ConnectionState state) {
            log.info("Connection {} to {} is {}", state.connection(), state.exchange(), state.up() ? "up" : "down");
            put(new Connected(state));
        }

        private void put(Message message) {
            queue.put(message);
            wake();
        }

        // The loop's thread

        /** Handles some of the messages that wait. Returns false if there were none. */
        boolean takeTurn() {
            int waiting = queue.size();
            if (waiting > queueMax.get()) {
                queueMax.accumulateAndGet(waiting, Math::max);
            }
            int handled = 0;
            Message message;
            while (handled < TURN && (message = queue.poll()) != null) {
                handle(message);
                handled++;
                tickIfDue();
            }
            return handled > 0;
        }

        /** Hands over what is left once every message is handled. */
        void finish() {
            queue.lossesLeft().forEach((connection, loss) -> safely(null, () -> missing(connection, loss)));
            safely(null, recorder::flush);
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

        /**
         * Nothing thrown may get out, not even an {@link Error}, or collecting would stop unnoticed, on
         * every exchange. {@code message} is what the work is about, or null.
         */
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

        Counts takeCounts() {
            return new Counts(pairs, trades.getAndSet(0), peak.getAndSet(0), delayMs, late.getAndSet(0),
                    gaps.getAndSet(0), lost.getAndSet(0), queueMax.getAndSet(0));
        }
    }

    /**
     * Handles what is queued, then hands over the unfinished minutes. Close the adapters first: what
     * comes after this call is ignored.
     */
    @Override
    public synchronized void close() {
        feeds.values().forEach(feed -> feed.queue.close());
        if (thread == null) {
            feeds.values().forEach(feed -> feed.queue.abandon());
            return;
        }
        wake();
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

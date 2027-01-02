package com.itwillf.scanner.detect;

import static com.itwillf.scanner.detect.PastCandles.HOUR_MS;
import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.store.BarStore;
import com.itwillf.store.StoreException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gives the detection its past, on a thread of its own: first what is stored, then candles from the
 * exchange for the pairs that lack more than an hour of the past day. Once the pairs have their
 * past, except for a few that keep failing, the detection of the exchange begins, in its turn as
 * {@link SharedStart} says. After that it does the same for each pair that appears later. There is one
 * for each exchange.
 */
public final class WarmUp implements AutoCloseable {

    /** The detection. Called on the market loop's thread. */
    interface Target {

        void history(BarChunk chunk);

        /** The first pairs of this exchange are ready. If it is the first one, these events go on. */
        void start(String exchange, Resumed resumed, Map<Instrument, OptionalLong> pairs);

        /** With the time of its listing for each pair that is new. */
        void ready(Map<Instrument, OptionalLong> pairs);
    }

    /**
     * @param retryMin    how long to wait after a failure; it doubles with each further one
     * @param retryMax    the longest wait; also how long a pair that is fetched may wait to be
     *                    stored together with others
     * @param connections how long to wait for the other connections after the first second of any
     * @param poll        how often to look for new pairs
     */
    record Timing(Duration retryMin, Duration retryMax, Duration connections, Duration poll) {

        static final Timing USUAL = new Timing(Duration.ofSeconds(5), Duration.ofSeconds(60),
                Duration.ofSeconds(30), Duration.ofMillis(500));
    }

    private static final Logger log = LoggerFactory.getLogger(WarmUp.class);

    /** Of the past day. A pair that lacks more is not evaluated yet. */
    public static final int MAX_UNKNOWN_MINUTES = 60;
    /**
     * How many fetched pairs are stored together. Each time, 25 blocks with all pairs so far are read,
     * merged and written again, which costs more CPU than anything else here. Together these pairs
     * hold about 50 MB.
     */
    private static final int BATCH = 500;
    /** Of the pairs, to begin. Without most of them the detection does not know the market. */
    private static final double MIN_PREPARED_SHARE = 0.9;
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(1);

    private final String exchange;
    private final BarStore store;
    private final Target target;
    private final SharedStart sharedStart;
    private final Clock clock;
    private final Timing timing;

    // Used by the warm-up's thread only, once it runs.
    private Coverage coverage;
    private Executor loop;
    private PastCandles candles;
    private KnownMinutes known;
    /** The hour to read next. */
    private long hourMs;
    private boolean haveRead;
    private Set<Instrument> lastCovered = Set.of();
    /** The pairs that are covered and ready, or on their way there. */
    private final Set<Instrument> taken = new HashSet<>();
    private final FetchedDays fetched = new FetchedDays();
    /** The pairs that have their past but are not evaluated yet. */
    private final Map<Instrument, OptionalLong> prepared = new HashMap<>();
    private final Set<Instrument> evaluated = new HashSet<>();
    private long firstSecondAt;
    private boolean started;

    private volatile int ready;

    private Thread thread; // guarded by this
    private volatile boolean closed;

    /** @param sharedStart the same for every exchange */
    public WarmUp(String exchange, BarStore store, LiveWatch target, SharedStart sharedStart, Clock clock) {
        this(exchange, store, target, sharedStart, clock, Timing.USUAL);
    }

    WarmUp(String exchange, BarStore store, Target target, SharedStart sharedStart, Clock clock,
           Timing timing) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.store = requireNonNull(store, "store");
        this.target = requireNonNull(target, "target");
        this.sharedStart = requireNonNull(sharedStart, "sharedStart");
        this.clock = requireNonNull(clock, "clock");
        this.timing = requireNonNull(timing, "timing");
    }

    /**
     * @param coverage the pairs to prepare
     * @param loop     runs work on the market loop's thread, in order with what this exchange
     *                 delivers; may drop it once closed
     */
    public synchronized void start(ExchangeAdapter adapter, Coverage coverage, Executor loop) {
        if (thread != null || closed) {
            throw new IllegalStateException("already started or closed");
        }
        this.coverage = requireNonNull(coverage, "coverage");
        this.loop = requireNonNull(loop, "loop");
        candles = new PastCandles(adapter, clock, timing.retryMin(), timing.retryMax());
        thread = Thread.ofPlatform().name("warm-up-" + exchange).daemon().start(this::run);
    }

    /** How many pairs are evaluated. */
    public int ready() {
        return ready;
    }

    private void run() {
        try {
            while (true) {
                try {
                    if (!haveRead) {
                        readStored();
                        haveRead = true;
                    }
                    lookForPairs();
                } catch (RuntimeException | Error e) {
                    // The next round goes on where this one stopped.
                    log.error("The warm-up of {} failed, trying again", exchange, e);
                    Thread.sleep(timing.retryMin());
                }
            }
        } catch (InterruptedException e) {
            // Closed.
        }
    }

    // What is stored

    /** One hour at a time, because an hour of 10 s bars alone can take 70 MB. */
    private void readStored() throws InterruptedException {
        long startedAt = System.nanoTime();
        if (known == null) {
            hourMs = PastCandles.startOfPast(clock.millis());
            known = new KnownMinutes(hourMs);
        }
        int blocks = 0;
        for (; hourMs < clock.millis(); hourMs += HOUR_MS) {
            Instant hour = Instant.ofEpochMilli(hourMs);
            for (int barSeconds : new int[] {60, 10}) {
                blocks += handOver(persistently("read price history", () -> read(barSeconds, hour)));
            }
        }
        log.info("Read {} blocks of price history with {} pairs of {} in {} ms", blocks, known.pairs(),
                exchange, (System.nanoTime() - startedAt) / 1_000_000);
    }

    private List<BarChunk> read(int barSeconds, Instant hour) {
        try {
            return store.read(exchange, barSeconds, hour, hour.plusMillis(HOUR_MS));
        } catch (IllegalArgumentException e) {
            // It will not get better. The exchange has what is missing now.
            log.warn("Cannot read the {} s bars of {} of {}: {}", barSeconds, exchange, hour, Failures.describe(e));
            return List.of();
        }
    }

    /** Waits until the loop is done with the blocks, so that they do not pile up in its queue. */
    private int handOver(List<BarChunk> chunks) throws InterruptedException {
        for (BarChunk chunk : chunks) {
            known.add(chunk);
            loop.execute(() -> target.history(chunk));
        }
        if (!chunks.isEmpty()) {
            onLoop(() -> { });
        }
        return chunks.size();
    }

    // The pairs

    /** One round. It lasts until a pair is fetched, but no longer than the poll time. */
    private void lookForPairs() throws InterruptedException {
        // Before the pairs, so that none of them is overlooked.
        boolean connected = isConnected();
        takeNewPairs(coverage.pairs());

        PastCandles.Day day = candles.poll(timing.poll());
        if (day != null && taken.contains(day.pair())) {
            fetched.add(day);
        }
        if (isStoringDue()) {
            // This may last as long as an outage of the database, so look at the pairs again then.
            storeFetched();
            return;
        }
        if (candles.isBusy()) {
            return;
        }
        if (started) {
            if (!prepared.isEmpty()) {
                Map<Instrument, OptionalLong> pairs = Map.copyOf(prepared);
                evaluate(pairs, () -> target.ready(pairs));
            }
        } else if (connected && isEnough(prepared.size())) {
            begin();
        }
    }

    /** Storing costs about the same for one pair as for many, so late ones wait for others. */
    private boolean isStoringDue() {
        if (fetched.size() == 0 || candles.isBusy()) {
            return fetched.size() >= BATCH;
        }
        return !candles.isFetching() || fetched.size() >= BATCH
                || !started && isEnough(prepared.size() + fetched.size())
                || fetched.haveWaited(timing.retryMax());
    }

    private boolean isEnough(int pairs) {
        return !taken.isEmpty() && pairs >= MIN_PREPARED_SHARE * taken.size();
    }

    private boolean isConnected() {
        if (firstSecondAt == 0 && coverage.hasBegun()) {
            firstSecondAt = System.nanoTime();
        }
        return coverage.isComplete() || firstSecondAt != 0
                && System.nanoTime() - firstSecondAt >= timing.connections().toNanos();
    }

    private void takeNewPairs(Set<Instrument> covered) {
        if (covered == lastCovered) {
            return;
        }
        for (Instrument pair : List.copyOf(taken)) {
            if (!covered.contains(pair)) {
                // If it is listed again, it is prepared again: the detection may have forgotten it.
                taken.remove(pair);
                candles.forget(pair);
                prepared.remove(pair);
                evaluated.remove(pair);
                fetched.remove(pair);
            }
        }
        ready = evaluated.size();
        for (Instrument pair : covered) {
            if (taken.add(pair)) {
                if (known.unknownInPastDay(pair, clock.millis()) > MAX_UNKNOWN_MINUTES) {
                    candles.fetch(pair);
                } else {
                    prepared.put(pair, OptionalLong.empty());
                }
            }
        }
        lastCovered = covered;
    }

    private void storeFetched() throws InterruptedException {
        List<BarChunk> chunks = fetched.chunks(exchange);
        for (BarChunk chunk : chunks) {
            loop.execute(() -> target.history(chunk));
        }
        onLoop(() -> { });
        for (BarChunk chunk : chunks) {
            persistently("store past candles", () -> put(chunk));
        }
        prepared.putAll(fetched.takeAll());
    }

    private Void put(BarChunk chunk) {
        try {
            store.put(chunk);
        } catch (IllegalArgumentException e) {
            log.warn("Cannot store {}, because the stored block is damaged: {}", chunk, Failures.describe(e));
        }
        return null;
    }

    private void begin() throws InterruptedException {
        Map<Instrument, OptionalLong> pairs = Map.copyOf(prepared);
        persistently("take over publishing", () -> {
            sharedStart.begin(exchange, resumed -> {
                // Nothing may come between the takeover and the resuming: what the store holds is ours
                // to change now.
                started = true;
                try {
                    evaluate(pairs, () -> target.start(exchange, resumed, pairs));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            return null;
        });
        if (Thread.interrupted()) {
            throw new InterruptedException("closed");
        }
        log.info("Warmed up: {} pairs of {} are ready, {} of them new", pairs.size(), exchange,
                pairs.values().stream().filter(OptionalLong::isPresent).count());
    }

    /** {@code begin} tells the target of these pairs. If it fails, they come again. */
    private void evaluate(Map<Instrument, OptionalLong> pairs, Runnable begin) throws InterruptedException {
        // Counted first, because a heartbeat may follow at once.
        evaluated.addAll(pairs.keySet());
        ready = evaluated.size();
        try {
            onLoop(begin);
        } catch (RuntimeException e) {
            evaluated.removeAll(pairs.keySet());
            ready = evaluated.size();
            throw e;
        }
        prepared.keySet().removeAll(pairs.keySet());
    }

    // Helpers

    /** Runs this on the loop's thread, after everything handed over before, and waits for its end. */
    private void onLoop(Runnable work) throws InterruptedException {
        CompletableFuture<Void> end = new CompletableFuture<>();
        loop.execute(() -> {
            try {
                work.run();
                end.complete(null);
            } catch (Throwable e) {
                end.completeExceptionally(e);
            }
        });
        try {
            // A loop that closes may drop the work. This is closed next then, which interrupts it.
            end.get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("The market loop could not do it", e.getCause());
        }
    }

    private interface Work<T> {
        T run() throws InterruptedException;
    }

    /** Again and again while the database fails. */
    private <T> T persistently(String what, Work<T> work) throws InterruptedException {
        for (int failures = 1; ; failures++) {
            try {
                T result = work.run();
                if (failures > 1) {
                    log.info("Could {} at last", what);
                }
                return result;
            } catch (StoreException e) {
                if (closed) {
                    throw new InterruptedException("closed");
                }
                if (failures == 1) {
                    log.warn("Cannot {}, trying again: {}", what, Failures.describe(e));
                }
                Thread.sleep(PastCandles.retryDelay(timing.retryMin(), timing.retryMax(), failures));
            }
        }
    }

    /** Close the adapter and the loop first. Waits for a second at most. */
    @Override
    public void close() {
        Thread running;
        synchronized (this) {
            closed = true;
            running = thread;
        }
        if (running == null) {
            return;
        }
        candles.close();
        running.interrupt();
        try {
            if (!running.join(CLOSE_LIMIT)) {
                // It waits for the database, and ends when that answers or its pool closes.
                log.info("The warm-up is still waiting for the database");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

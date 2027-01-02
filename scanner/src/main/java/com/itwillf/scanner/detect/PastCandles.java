package com.itwillf.scanner.detect;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches the past day of pairs from the exchange, 4 pairs at a time, and finds out which of them
 * are new. What fails is tried again until it works or the pair is forgotten.
 */
final class PastCandles implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PastCandles.class);

    static final long MINUTE_MS = 60_000;
    static final long HOUR_MS = 60 * MINUTE_MS;
    /** The most that one request returns. */
    private static final int MINUTES_PER_REQUEST = 1_000;
    private static final int PAIRS_AT_A_TIME = 4;
    /** Then the other pairs no longer wait for it, if there are enough of them. */
    private static final int MAX_FAILURES = 3;
    /** Those that are done wait here, and hold up the rest once it is full. A day has about 100 KB. */
    private static final int MAX_DONE = 50;

    private final ExchangeAdapter adapter;
    private final Clock clock;
    private final Duration retryMin;
    private final Duration retryMax;
    private final ScheduledThreadPoolExecutor workers;
    private final BlockingQueue<Day> done = new ArrayBlockingQueue<>(MAX_DONE);
    private final Set<Instrument> wanted = ConcurrentHashMap.newKeySet();
    /** Those of them that should come soon. */
    private final Set<Instrument> expected = ConcurrentHashMap.newKeySet();

    /**
     * @param fromMs   the start of an hour
     * @param minutes  from there on; null where unknown or before the pair was listed
     * @param listedAt only for a pair that is new
     */
    record Day(Instrument pair, long fromMs, Bar[] minutes, OptionalLong listedAt) {
    }

    PastCandles(ExchangeAdapter adapter, Clock clock, Duration retryMin, Duration retryMax) {
        this.adapter = adapter;
        this.clock = clock;
        this.retryMin = retryMin;
        this.retryMax = retryMax;
        workers = new ScheduledThreadPoolExecutor(PAIRS_AT_A_TIME,
                Thread.ofPlatform().name("past-candles-", 1).daemon().factory(),
                new ThreadPoolExecutor.DiscardPolicy());
    }

    /** The start of the hour in which the part of the past begins that the normals look at. */
    static long startOfPast(long nowMs) {
        long fromMs = nowMs - 24 * HOUR_MS - 15 * MINUTE_MS;
        return fromMs - Math.floorMod(fromMs, HOUR_MS);
    }

    void fetch(Instrument pair) {
        wanted.add(pair);
        expected.add(pair);
        workers.execute(() -> run(pair, 0));
    }

    void forget(Instrument pair) {
        wanted.remove(pair);
        expected.remove(pair);
    }

    /** Whether there is a pair that should come soon. */
    boolean isBusy() {
        return !expected.isEmpty();
    }

    /** Whether there is any pair left to fetch, however often it failed. */
    boolean isFetching() {
        return !wanted.isEmpty();
    }

    /** The next pair that is done, or null if there is none within this time. */
    Day poll(Duration patience) throws InterruptedException {
        Day day = done.poll(patience.toMillis(), TimeUnit.MILLISECONDS);
        if (day != null) {
            forget(day.pair());
        }
        return day;
    }

    private void run(Instrument pair, int failures) {
        if (!wanted.contains(pair)) {
            return;
        }
        try {
            done.put(read(pair));
        } catch (InterruptedException e) {
            // The adapter was closed, or this was. Either way it is over.
        } catch (Throwable e) {
            int count = failures + 1;
            if (count == MAX_FAILURES) {
                // Not before, since the first failure may only mean that the adapter is closing.
                log.warn("Cannot get the past of {} on {} yet, trying again: {}",
                        Failures.printable(pair.symbol()), pair.exchange(), Failures.describe(e));
                expected.remove(pair);
            }
            workers.schedule(() -> run(pair, count), retryDelay(retryMin, retryMax, count).toMillis(),
                    TimeUnit.MILLISECONDS);
        }
    }

    /** Doubles with each failure. */
    static Duration retryDelay(Duration min, Duration max, int failures) {
        Duration delay = min.multipliedBy(1L << Math.min(failures - 1, 20));
        return delay.compareTo(max) < 0 ? delay : max;
    }

    private Day read(Instrument pair) throws IOException, InterruptedException {
        long nowMs = clock.millis();
        long fromMs = startOfPast(nowMs);
        int count = (int) ((nowMs - fromMs) / MINUTE_MS); // The current minute is not over.
        long toMs = fromMs + count * MINUTE_MS;
        SortedMap<Long, Bar> candles = new TreeMap<>();
        for (long at = fromMs; at < toMs; at += MINUTES_PER_REQUEST * MINUTE_MS) {
            candles.putAll(adapter.candles(pair, at, Math.min(toMs, at + MINUTES_PER_REQUEST * MINUTE_MS))
                    .minutes());
        }

        OptionalLong listedAt = OptionalLong.empty();
        if (candles.isEmpty() || candles.firstKey() > fromMs) {
            // It is new, or just did not trade at first.
            OptionalLong firstTraded = adapter.firstTradedMs(pair);
            if (firstTraded.isPresent() && firstTraded.getAsLong() >= fromMs) {
                listedAt = firstTraded;
            } else if (firstTraded.isEmpty() && candles.isEmpty()) {
                listedAt = OptionalLong.of(toMs); // Trading is about to begin.
            }
        }
        Bar[] minutes = new Bar[count];
        for (int i = 0; i < count; i++) {
            long startMs = fromMs + i * MINUTE_MS;
            if (startMs >= listedAt.orElse(fromMs)) {
                minutes[i] = candles.getOrDefault(startMs, Bar.NONE);
            }
        }
        return new Day(pair, fromMs, minutes, listedAt);
    }

    /** Does not wait: a request may take a moment to end. */
    @Override
    public void close() {
        workers.shutdownNow();
    }
}

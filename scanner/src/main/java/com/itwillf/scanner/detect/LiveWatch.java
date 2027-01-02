package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@link MarketWatch} of the market loop, and what other threads may know of it. Everything
 * but {@link #state} and {@link #takeCounts} is for the loop's thread.
 */
public final class LiveWatch implements BarSink, WarmUp.Target {

    private static final Logger log = LoggerFactory.getLogger(LiveWatch.class);

    private static final long SECOND_MS = 1_000;

    /** As of the newest second of any exchange. {@code byExchange} has every exchange, in order. */
    record State(int openEvents, Map<String, Feed> byExchange) {

        /** Whether any exchange is. */
        boolean isWarm() {
            return byExchange.values().stream().anyMatch(Feed::warm);
        }
    }

    /**
     * @param warm         whether the warm-up is over and a second has been evaluated since
     * @param lastSecondMs the end of its newest second; 0 before any
     * @param knownShare   of the ready pairs, as {@link MarketWatch.Feed} explains
     */
    record Feed(boolean warm, long lastSecondMs, double knownShare) {
    }

    /**
     * Since the last call.
     *
     * @param secondMsMax the longest time that one second of one connection took
     */
    public record Counts(int detections, long secondMsMax) {
    }

    private final MarketWatch watch;
    private final AtomicInteger detections = new AtomicInteger();
    private final AtomicLong longestNanos = new AtomicLong();
    private volatile State state = new State(0, Map.of());

    // Used by the loop's thread only.
    private final Set<String> started = new HashSet<>();
    /** By exchange, what was logged last. */
    private final Map<String, Set<String>> sharedTickers = new HashMap<>();
    /** The end of the newest second of any exchange. */
    private long newestMs;

    public LiveWatch(MarketWatch watch) {
        this.watch = requireNonNull(watch, "watch");
    }

    @Override
    public void closed(ClosedSecond second) {
        long startedAt = System.nanoTime();
        watch.sink(second.exchange()).closed(second);
        if (second.startMs() >= newestMs) {
            // Once a second in all, because it looks at every pair of every exchange.
            newestMs = second.startMs() + SECOND_MS;
            look();
        }
        longestNanos.accumulateAndGet(System.nanoTime() - startedAt, Math::max);
    }

    private void look() {
        MarketWatch.State now = watch.state();
        detections.addAndGet(now.detections());
        Map<String, Feed> feeds = new LinkedHashMap<>();
        now.byExchange().forEach((exchange, feed) -> {
            feeds.put(exchange, new Feed(started.contains(exchange), feed.lastSecondMs(), feed.knownShare()));
            logSharedTickers(exchange, feed.sharedTickers());
        });
        state = new State(now.openEvents(), Collections.unmodifiableMap(feeds));
    }

    /** Only when they change. */
    private void logSharedTickers(String exchange, Set<String> tickers) {
        if (!tickers.equals(sharedTickers.getOrDefault(exchange, Set.of())) && !tickers.isEmpty()) {
            log.warn("Several coins on {} have the same ticker, and coins.yml does not tell them apart: {}",
                    exchange, tickers.stream().sorted().map(Failures::printable).collect(Collectors.joining(" ")));
        }
        sharedTickers.put(exchange, tickers);
    }

    @Override
    public void unknown(Instrument pair, long startMs) {
        watch.sink(pair.exchange()).unknown(pair, startMs);
    }

    @Override
    public void history(BarChunk chunk) {
        watch.history(chunk);
    }

    @Override
    public void start(String exchange, Resumed resumed, Map<Instrument, OptionalLong> pairs) {
        try {
            if (started.isEmpty()) {
                watch.resume(resumed.events(), resumed.links());
            }
        } finally {
            // First, because the heartbeat should tell of a detection that fails.
            started.add(exchange);
            ready(pairs);
        }
    }

    @Override
    public void ready(Map<Instrument, OptionalLong> pairs) {
        watch.ready(pairs);
    }

    // Any thread

    State state() {
        return state;
    }

    public int openEvents() {
        return state.openEvents();
    }

    /** For one caller, because it starts the counts again. */
    public Counts takeCounts() {
        return new Counts(detections.getAndSet(0), longestNanos.getAndSet(0) / 1_000_000);
    }
}

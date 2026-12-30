package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@link MarketWatch} of the market loop, and what other threads may know of it. Everything
 * but {@link #state} and {@link #takeCounts} is for the loop's thread.
 */
public final class LiveWatch implements BarSink, WarmUp.Target {

    /**
     * As of the newest second.
     *
     * @param warm         whether the warm-up is over and a second has been evaluated since
     * @param lastSecondMs its end; 0 before any
     * @param knownShare   of the ready pairs, as {@link MarketWatch.Feed} explains
     */
    record State(boolean warm, int openEvents, long lastSecondMs, double knownShare) {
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
    private volatile State state = new State(false, 0, 0, 0);
    private boolean started;

    public LiveWatch(MarketWatch watch) {
        this.watch = requireNonNull(watch, "watch");
    }

    @Override
    public void closed(ClosedSecond second) {
        long startedAt = System.nanoTime();
        watch.sink(second.exchange()).closed(second);
        if (second.startMs() >= state.lastSecondMs()) {
            // Once a second, because it looks at every pair.
            MarketWatch.State now = watch.state();
            detections.addAndGet(now.detections());
            MarketWatch.Feed feed = now.byExchange().get(second.exchange());
            state = new State(started, now.openEvents(), feed.lastSecondMs(), feed.knownShare());
        }
        longestNanos.accumulateAndGet(System.nanoTime() - startedAt, Math::max);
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
    public void start(List<TrackedEvent> resumed, Map<Instrument, OptionalLong> pairs) {
        try {
            watch.resume(resumed, List.of());
        } finally {
            // First, because the heartbeat should tell of a detection that fails.
            started = true;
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

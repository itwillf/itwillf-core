package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.scanner.detect.Failures;
import com.itwillf.store.BarStore;
import com.itwillf.store.Cleanup;
import com.itwillf.store.StoreException;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rolls minutes up into hours and then deletes old bars, once an hour. The first round comes a
 * minute after the start, so that frequent deploys do not put this off.
 */
final class Housekeeping implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(Housekeeping.class);

    private static final Duration FIRST = Duration.ofMinutes(1);
    private static final Duration INTERVAL = Duration.ofHours(1);

    private final List<String> exchanges;
    private final BarStore store;
    private final Cleanup cleanup;
    private final Clock clock;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("housekeeping").daemon().factory());

    Housekeeping(Collection<String> exchanges, BarStore store, Cleanup cleanup, Clock clock) {
        this.exchanges = List.copyOf(exchanges);
        this.store = requireNonNull(store, "store");
        this.cleanup = requireNonNull(cleanup, "cleanup");
        this.clock = requireNonNull(clock, "clock");
    }

    void start() {
        timer.scheduleWithFixedDelay(this::run, FIRST.toSeconds(), INTERVAL.toSeconds(), TimeUnit.SECONDS);
    }

    /** One round. Rolls up first, because the cleanup deletes minutes. */
    void run() {
        for (String exchange : exchanges) {
            attempt("roll up the price history of " + exchange, () -> store.rollUp(exchange, clock.instant()));
        }
        attempt("delete old price history",
                () -> log.info("Deleted {} old blocks of price history", cleanup.run(clock.instant())));
    }

    /** Nothing thrown may get out, or the timer would never run again. */
    private void attempt(String what, Runnable work) {
        try {
            work.run();
        } catch (Throwable e) {
            if (!timer.isShutdown()) { // else it was cut off
                log.warn("Could not {}; trying again next time: {}", what, Failures.describe(e),
                        StoreException.traceOf(e));
            }
        }
    }

    /** Does not wait. The database undoes what is unfinished. */
    @Override
    public void close() {
        timer.shutdownNow();
    }
}

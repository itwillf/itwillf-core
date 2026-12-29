package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;

/** What the page is told about the scanner: whether it receives data, and for how many pairs. */
public final class Heartbeat {

    /** How old the newest second may be. */
    private static final long RECENT_MS = 15_000;
    private static final double MIN_KNOWN_SHARE = 0.5;

    private final String exchange;
    private final LiveWatch watch;
    private final IntSupplier pairs;
    private final Clock clock;

    public Heartbeat(String exchange, LiveWatch watch, IntSupplier pairs, Clock clock) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.watch = requireNonNull(watch, "watch");
        this.pairs = requireNonNull(pairs, "pairs");
        this.clock = requireNonNull(clock, "clock");
    }

    /** Empty until the warm-up is over: the page must not say that nothing is unusual before. */
    public Optional<ScannerStatus> status() {
        LiveWatch.State state = watch.state();
        if (!state.warm()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        boolean up = now.toEpochMilli() - state.lastSecondMs() <= RECENT_MS
                && state.knownShare() >= MIN_KNOWN_SHARE;
        return Optional.of(new ScannerStatus(now, pairs.getAsInt(), List.of(new ExchangeStatus(exchange, up))));
    }
}

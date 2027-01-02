package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;

/**
 * What the page is told about the scanner: which exchanges it receives data from, and for how many
 * pairs.
 */
public final class Heartbeat {

    /** How old the newest second may be. */
    private static final long RECENT_MS = 15_000;
    private static final double MIN_KNOWN_SHARE = 0.5;

    private final LiveWatch watch;
    private final IntSupplier pairs;
    private final Clock clock;

    /** @param pairs how many are evaluated on all exchanges together */
    public Heartbeat(LiveWatch watch, IntSupplier pairs, Clock clock) {
        this.watch = requireNonNull(watch, "watch");
        this.pairs = requireNonNull(pairs, "pairs");
        this.clock = requireNonNull(clock, "clock");
    }

    /**
     * Empty until the first exchange is warm: the page must not say that nothing is unusual before.
     * From then on every exchange is listed, and one that is not warm is down.
     */
    public Optional<ScannerStatus> status() {
        LiveWatch.State state = watch.state();
        if (!state.isWarm()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        List<ExchangeStatus> exchanges = state.byExchange().entrySet().stream()
                .map(entry -> new ExchangeStatus(entry.getKey(), isUp(entry.getValue(), now))).toList();
        return Optional.of(new ScannerStatus(now, pairs.getAsInt(), exchanges));
    }

    private static boolean isUp(LiveWatch.Feed feed, Instant now) {
        return feed.warm() && now.toEpochMilli() - feed.lastSecondMs() <= RECENT_MS
                && feed.knownShare() >= MIN_KNOWN_SHARE;
    }
}

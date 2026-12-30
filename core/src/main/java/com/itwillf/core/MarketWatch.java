package com.itwillf.core;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.Detector;
import com.itwillf.core.event.AllPrices;
import com.itwillf.core.event.EventBook;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Watches one exchange: past bars and closed seconds in, events out. Live detection, replay and
 * tests all run this. Time comes from the seconds themselves. Not thread-safe.
 */
public final class MarketWatch implements BarSink {

    private static final long SECOND_MS = 1_000;

    private final Detector detector;
    private final AllPrices prices;
    private final EventBook events;
    private final Consumer<TrackedEvent> changed;
    private final Consumer<Detection> detected;
    private int detections;
    private long lastSecondMs;

    /**
     * @param openEvents   events that are not over
     * @param detections   since the last call, those too weak for an event included
     * @param lastSecondMs the end of the newest closed second of any connection; 0 before any
     * @param knownShare   of the ready pairs, those whose newest second is known and no more than
     *                     15 s older than that; 0 if no pair is ready
     */
    public record State(int openEvents, int detections, long lastSecondMs, double knownShare) {
    }

    /** @param changed receives every event that is to be published, in its newest state */
    public MarketWatch(String exchange, DetectionSettings settings, CoinTable coins,
                       Supplier<UUID> ids, Consumer<TrackedEvent> changed) {
        this(exchange, settings, coins, ids, changed, detection -> { });
    }

    /** @param detected receives every detection, before the events that it changes */
    public MarketWatch(String exchange, DetectionSettings settings, CoinTable coins,
                       Supplier<UUID> ids, Consumer<TrackedEvent> changed,
                       Consumer<Detection> detected) {
        detector = new Detector(settings, coins, null);
        CoinIdentity identity = new CoinIdentity(List.of(exchange), new CoinRules(Set.of(), Set.of()));
        prices = new AllPrices(Map.of(exchange, new AllPrices.Source(detector.prices(), coins)),
                identity);
        events = new EventBook(settings, identity, Map.of(exchange, coins), ids);
        this.changed = changed;
        this.detected = detected;
    }

    /** Past bars, in any order, and every minute that is finished from now on. */
    public void history(BarChunk chunk) {
        detector.history(chunk);
    }

    /**
     * These pairs have their history and are evaluated from now on.
     *
     * @param listedAtMs only for a pair that is new on the exchange
     */
    public void ready(Map<Instrument, OptionalLong> listedAtMs) {
        detector.ready(listedAtMs);
    }

    /** Goes on with these events after a restart. To be called before any pair is ready. */
    public void resume(List<TrackedEvent> recent) {
        events.resume(recent);
    }

    @Override
    public void closed(ClosedSecond second) {
        long endMs = second.startMs() + SECOND_MS;
        lastSecondMs = Math.max(lastSecondMs, endMs);
        List<Detection> found = detector.closed(second);
        detections += found.size();
        found.forEach(detected);
        events.second(endMs, found, prices).forEach(changed);
    }

    @Override
    public void unknown(Instrument pair, long startMs) {
        detector.unknown(pair, startMs);
    }

    /** Starts the count of detections again, so it is for one caller. */
    public State state() {
        State state = new State(events.openEvents(), detections, lastSecondMs,
                detector.knownShare(lastSecondMs));
        detections = 0;
        return state;
    }
}

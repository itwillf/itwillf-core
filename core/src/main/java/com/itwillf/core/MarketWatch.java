package com.itwillf.core;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Watches several exchanges: past bars and closed seconds in, events out. Live detection, replay
 * and tests all run this. Time comes from the seconds themselves. Not thread-safe: everything runs
 * on one thread.
 *
 * <p>An exchange that is not ready changes no event of the others, except that its tickers are
 * compared with theirs already. That decides what coins are called. Its own events from before a
 * restart go on.
 */
public final class MarketWatch {

    private static final long SECOND_MS = 1_000;
    private static final long MINUTE_MS = 60_000;
    /** More than an exchange may run behind before its prices count as unknown. */
    private static final long RECENT_MS = 15_000;

    /** In order. */
    private final Map<String, Exchange> exchanges = new LinkedHashMap<>();
    private final CoinIdentity identity;
    private final EventBook events;
    private final Consumer<TrackedEvent> changed;
    private final Consumer<CoinLink> joined;
    private final Consumer<Detection> detected;
    private AllPrices prices;
    private int detections;
    /** The end of the newest second of any exchange. */
    private long nowMs;
    /** When identities were last compared; 0 if they are to be compared now. */
    private long comparedMs;
    /** What was compared then. */
    private Map<Listing, Quote> listings = Map.of();

    /**
     * @param openEvents events that are not over
     * @param detections since the last call, those too weak for an event included
     * @param byExchange every exchange, in order
     */
    public record State(int openEvents, int detections, Map<String, Feed> byExchange) {
    }

    /**
     * What is known of one exchange.
     *
     * @param lastSecondMs  the end of the newest closed second of any connection; 0 before any
     * @param knownShare    of the ready pairs, those whose newest second is known and no more than
     *                      15 s older than that; 0 if no pair is ready
     * @param sharedTickers those that several of its coins have after renames, as of the past
     *                      minute. Prices do not join them with another exchange. coins.yml should
     *                      tell them apart
     */
    public record Feed(long lastSecondMs, double knownShare, Set<String> sharedTickers) {
    }

    /**
     * @param coins    the exchanges in order; the stocks of the first serve those with too few
     * @param changed  receives every event that is to be published, in its newest state
     * @param joined   receives what turned out to be the same coin, before the events that it changes
     * @param detected receives every detection, before the events that it changes
     */
    public MarketWatch(SequencedMap<String, CoinTable> coins, CoinRules rules,
                       DetectionSettings settings, Supplier<UUID> ids,
                       Consumer<TrackedEvent> changed, Consumer<CoinLink> joined,
                       Consumer<Detection> detected) {
        Detector first = null;
        for (Map.Entry<String, CoinTable> entry : coins.entrySet()) {
            Detector detector = new Detector(settings, entry.getValue(), first);
            exchanges.put(entry.getKey(), new Exchange(detector, entry.getValue()));
            first = first == null ? detector : first;
        }
        identity = new CoinIdentity(List.copyOf(coins.keySet()), rules);
        events = new EventBook(settings, identity, coins, ids);
        prices = allPrices();
        this.changed = changed;
        this.joined = joined;
        this.detected = detected;
    }

    /** Receives the seconds of this exchange. */
    public BarSink sink(String exchange) {
        return exchange(exchange);
    }

    /** Past bars, in any order, and every minute that is finished from now on. */
    public void history(BarChunk chunk) {
        exchange(chunk.exchange()).detector.history(chunk);
    }

    /**
     * These pairs have their history and are evaluated from now on. Exchanges may be ready at
     * different times.
     *
     * @param listedAtMs only for a pair that is new on the exchange
     */
    public void ready(Map<Instrument, OptionalLong> listedAtMs) {
        Map<Exchange, Map<Instrument, OptionalLong>> byExchange = new LinkedHashMap<>();
        listedAtMs.forEach((pair, listed) -> byExchange
                .computeIfAbsent(exchange(pair.exchange()), exchange -> new HashMap<>())
                .put(pair, listed));
        byExchange.forEach((exchange, pairs) -> {
            exchange.detector.ready(pairs);
            exchange.isReady = true;
        });
        prices = allPrices();
    }

    /**
     * Goes on with these events and joined coins after a restart. To be called before any pair is
     * ready.
     */
    public void resume(List<TrackedEvent> recent, List<CoinLink> links) {
        identity.load(links);
        events.resume(recent);
        // Names need the tickers of now, not those of up to a minute ago. That would be a check too
        // many, so the count of them starts again.
        identity.startOver();
        comparedMs = 0;
    }

    /** Starts the count of detections again, so it is for one caller. */
    public State state() {
        Map<String, Feed> feeds = new LinkedHashMap<>();
        exchanges.forEach((name, exchange) -> feeds.put(name, new Feed(exchange.lastSecondMs,
                exchange.detector.knownShare(exchange.lastSecondMs), exchange.sharedTickers)));
        State state = new State(events.openEvents(), detections,
                Collections.unmodifiableMap(feeds));
        detections = 0;
        return state;
    }

    /** Every listing as of the latest check of what is the same coin. A new map with each check. */
    public Map<Listing, Quote> listings() {
        return listings;
    }

    private Exchange exchange(String name) {
        Exchange exchange = exchanges.get(name);
        if (exchange == null) {
            throw new IllegalArgumentException("not watched: " + name);
        }
        return exchange;
    }

    /**
     * An exchange that is not ready makes no detections. If its pairs counted, a coin that moves on
     * both would look as if it moved on the other one alone. But its open events go on with its
     * prices.
     */
    private AllPrices allPrices() {
        Map<String, AllPrices.Source> sources = new LinkedHashMap<>();
        exchanges.forEach((name, exchange) -> sources.put(name, new AllPrices.Source(
                exchange.detector.prices(), exchange.coins, exchange.isInUse())));
        return new AllPrices(sources, identity);
    }

    /**
     * Once a minute, by the clock of the exchange that is ahead, so that checks are at least a
     * minute apart. They are hardly ever more: after a pause of all exchanges, the first one to go
     * on finds the prices of the others too old, and the count of checks starts again.
     */
    private void compareCoins() {
        if (nowMs - comparedMs < MINUTE_MS) {
            return;
        }
        comparedMs = nowMs;
        Map<Listing, Quote> now = new HashMap<>();
        exchanges.forEach((name, exchange) -> {
            boolean isRecent = exchange.lastSecondMs >= nowMs - RECENT_MS;
            exchange.sharedTickers = exchange.detector.sharedTickers();
            exchange.detector.quotes().forEach((ticker, quote) -> now.put(
                    new Listing(name, ticker),
                    isRecent ? quote : new Quote(Double.NaN, quote.lastTradeMs())));
        });
        listings = Collections.unmodifiableMap(now);
        identity.compare(nowMs, listings).forEach(joined);
    }

    private final class Exchange implements BarSink {

        final Detector detector;
        final CoinTable coins;
        /** Whether any pair is. */
        boolean isReady;
        long lastSecondMs;
        Set<String> sharedTickers = Set.of();

        Exchange(Detector detector, CoinTable coins) {
            this.detector = detector;
            this.coins = coins;
        }

        /** As long as none is ready, there is no other one to disturb. */
        boolean isInUse() {
            return isReady || exchanges.values().stream().noneMatch(exchange -> exchange.isReady);
        }

        @Override
        public void closed(ClosedSecond second) {
            long endMs = second.startMs() + SECOND_MS;
            lastSecondMs = Math.max(lastSecondMs, endMs);
            nowMs = Math.max(nowMs, endMs);
            List<Detection> found = detector.closed(second);
            compareCoins();
            if (!isInUse()) {
                // Its clock must not make events of the others look interrupted.
                return;
            }
            detections += found.size();
            found.forEach(detected);
            events.second(endMs, found, prices).forEach(changed);
        }

        @Override
        public void unknown(Instrument pair, long startMs) {
            detector.unknown(pair, startMs);
        }
    }
}

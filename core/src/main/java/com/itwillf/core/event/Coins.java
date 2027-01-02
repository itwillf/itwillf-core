package com.itwillf.core.event;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Which coin a pair or an event is about, and where else that coin trades. */
final class Coins {

    /** Before any price. */
    static final long UNKNOWN = 0;
    /** An exchange that was last heard of longer ago may be down, though nobody has noticed. */
    static final long HEARD_MS = 15_000;
    /** More than a connection may run behind before it counts as lost. */
    static final long BEHIND_MS = 60_000;
    private static final long SECOND_MS = 1_000;

    private final CoinIdentity identity;
    /** By exchange, in order. */
    private final Map<String, CoinTable> tables;
    private final double minDayVolumeUsd;

    Coins(CoinIdentity identity, Map<String, CoinTable> tables, DetectionSettings settings) {
        this.identity = identity;
        this.tables = Collections.unmodifiableMap(new LinkedHashMap<>(tables));
        minDayVolumeUsd = settings.minDayVolumeUsd();
    }

    /** How start prices and the lead are stored: "XYZUSDT", or "bybit:XYZUSDT". */
    static String keyOf(Instrument pair) {
        return Listing.key(pair.exchange(), pair.symbol());
    }

    List<String> exchanges() {
        return List.copyOf(tables.keySet());
    }

    boolean isWatched(String exchange) {
        return tables.containsKey(exchange);
    }

    /** Grows when coins are joined, so that a key may be another one than before. */
    long version() {
        return identity.version();
    }

    Listing listingOf(Detection detection) {
        return listing(detection.pair().exchange(), detection.coin());
    }

    /** @param base or a whole pair, such as USDT/TRY */
    Listing listing(String exchange, String base) {
        CoinTable table = tables.get(exchange);
        return new Listing(exchange, table == null ? base : table.ticker(base));
    }

    double units(String exchange, String base) {
        CoinTable table = tables.get(exchange);
        return table == null ? 1 : table.units(base);
    }

    String key(Listing listing) {
        return identity.key(listing);
    }

    /** Whether every exchange that may have another coin of that name was heard. */
    boolean isNameKnown(Listing listing) {
        return identity.isNameKnown(listing);
    }

    String name(Listing listing) {
        return identity.name(listing);
    }

    /** The same coin on the other exchanges, whether they have it or not. */
    List<Listing> elsewhere(Listing listing) {
        return tables.keySet().stream()
                .filter(exchange -> !exchange.equals(listing.exchange()))
                // Only equal tickers are ever joined.
                .map(exchange -> new Listing(exchange, listing.ticker()))
                .filter(other -> key(other).equals(key(listing)))
                .toList();
    }

    /**
     * The coin's largest liquid dollar pair on any exchange but this one that is fit and whose price
     * is known, and was at a second after {@code afterMs}. An exchange that has fallen silent keeps
     * its last price until somebody notices. Null if there is none.
     */
    Instrument liquidElsewhere(String key, String exchange, Predicate<Instrument> isFit,
                               long afterMs, long nowMs, Prices prices) {
        return prices.pairsOf(key).stream()
                .filter(pair -> !pair.exchange().equals(exchange)
                        && isLiquidDollar(pair, prices)
                        && prices.price(pair) > 0
                        && isFit.test(pair)
                        && lastKnownMs(pair, afterMs, nowMs, prices) != UNKNOWN)
                .min(Comparator.comparingDouble(prices::dayVolume).reversed()
                        .thenComparing(Coins::keyOf))
                .orElse(null);
    }

    /** Whether it is paid for in dollars, and enough of it is traded. False for null. */
    boolean isLiquidDollar(Instrument pair, Prices prices) {
        return pair != null && tables.get(pair.exchange()).dollars().contains(pair.quote())
                && prices.dayVolume(pair) >= minDayVolumeUsd;
    }

    /** The last second after the first time and until the second that has a price; or UNKNOWN. */
    static long lastKnownMs(Instrument pair, long afterMs, long untilMs, Prices prices) {
        for (long ms = untilMs; ms > afterMs; ms -= SECOND_MS) {
            if (prices.priceAt(pair, ms) > 0) {
                return ms;
            }
        }
        return UNKNOWN;
    }
}

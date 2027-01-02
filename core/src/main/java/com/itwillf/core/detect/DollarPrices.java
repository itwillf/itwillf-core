package com.itwillf.core.detect;

import com.itwillf.core.market.Instrument;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** The detector's pairs in dollars, now and up to 6 minutes back. */
final class DollarPrices implements Prices {

    private static final long SECOND_MS = 1_000;

    /** The detector's own, which changes. */
    private final Map<Instrument, WatchedPair> pairs;
    private final UsdRates rates;
    private Map<String, Set<Instrument>> byCoin = Map.of();
    private Map<String, WatchedPair> liquidPairs = Map.of();
    private Map<String, Instrument> liquid = Map.of();
    private Set<String> cryptoMarket = Set.of();

    DollarPrices(Map<Instrument, WatchedPair> pairs, UsdRates rates) {
        this.pairs = pairs;
        this.rates = rates;
    }

    void coins(Map<String, Set<Instrument>> newByCoin, Map<String, WatchedPair> newLiquid,
               Collection<WatchedPair> crypto) {
        byCoin = new HashMap<>();
        newByCoin.forEach((coin, of) -> byCoin.put(coin, Set.copyOf(of)));
        liquidPairs = newLiquid;
        Map<String, Instrument> instruments = new HashMap<>();
        newLiquid.forEach((coin, pair) -> instruments.put(coin, pair.pair));
        // Always a new object, by which others notice that something may have changed.
        liquid = Collections.unmodifiableMap(instruments);
        Set<String> names = new HashSet<>();
        crypto.forEach(pair -> names.add(pair.coin));
        cryptoMarket = Set.copyOf(names);
    }

    /** The pairs of every coin. */
    Map<String, Set<Instrument>> byCoin() {
        return byCoin;
    }

    /** The largest dollar pair of this coin; null if it is not liquid. */
    WatchedPair liquidPair(String coin) {
        return liquidPairs.get(coin);
    }

    @Override
    public double price(Instrument instrument) {
        WatchedPair pair = watched(instrument);
        if (pair == null) {
            return Double.NaN;
        }
        long second = pair.seconds.last();
        double price = pair.seconds.price(second);
        if (pair.dollarPair) {
            return price;
        }
        double rate = rates.rate(instrument.quote(), (second + 1) * SECOND_MS);
        if (pair.rateSource == pair && !Double.isNaN(rate)) {
            return price;
        }
        return price * rate;
    }

    @Override
    public double priceAt(Instrument instrument, long ms) {
        WatchedPair pair = watched(instrument);
        long second = Math.floorDiv(ms, SECOND_MS) - 1;
        return pair == null ? Double.NaN : pair.seconds.price(second) * rateAt(pair, second);
    }

    @Override
    public double buyVolume(Instrument instrument, long fromMs, long toMs) {
        return volume(instrument, fromMs, toMs, true);
    }

    @Override
    public double volume(Instrument instrument, long fromMs, long toMs) {
        return volume(instrument, fromMs, toMs, false);
    }

    private double volume(Instrument instrument, long fromMs, long toMs, boolean onlyBuys) {
        WatchedPair pair = watched(instrument);
        long from = Math.floorDiv(fromMs, SECOND_MS);
        long end = Math.floorDiv(toMs, SECOND_MS);
        if (pair == null || !pair.seconds.isKnown(from, end)) {
            return Double.NaN;
        }
        double volume = onlyBuys
                ? pair.seconds.buyVolume(from, end) : pair.seconds.volume(from, end);
        return volume * rates.rate(instrument.quote(), (pair.seconds.last() + 1) * SECOND_MS);
    }

    @Override
    public double dayVolume(Instrument instrument) {
        WatchedPair pair = watched(instrument);
        return pair == null ? Double.NaN : pair.dayVolume()
                * rates.rate(instrument.quote(), (pair.seconds.last() + 1) * SECOND_MS);
    }

    @Override
    public boolean isEvaluated(Instrument instrument) {
        WatchedPair pair = watched(instrument);
        return pair != null && pair.isReady();
    }

    @Override
    public boolean canDetect(Instrument instrument) {
        return isEvaluated(instrument) && watched(instrument).hasShortestWindow();
    }

    @Override
    public boolean isNew(String coin) {
        return !byCoin.isEmpty() && pairsOf(coin).stream().map(this::watched).filter(Objects::nonNull)
                .allMatch(pair -> pair.isYoung((pair.seconds.last() + 1) * SECOND_MS));
    }

    @Override
    public Set<Instrument> pairsOf(String coin) {
        return byCoin.getOrDefault(coin, Set.of());
    }

    @Override
    public Map<String, Instrument> liquid() {
        return liquid;
    }

    @Override
    public Set<String> cryptoMarket() {
        return cryptoMarket;
    }

    /** Null for a pair that is not watched now. */
    private WatchedPair watched(Instrument instrument) {
        WatchedPair pair = pairs.get(instrument);
        return pair == null || pair.connection == WatchedPair.NOWHERE ? null : pair;
    }

    /**
     * What turns this pair's price at the end of a second into dollars. 1 for a pair whose price
     * stays in its quote currency.
     */
    double rateAt(WatchedPair pair, long second) {
        WatchedPair source = pair.rateSource;
        if (pair.dollarPair || source == pair) {
            return 1;
        }
        if (source == null) {
            return Double.NaN;
        }
        // A rate from before a move would make a move of the pair out of it.
        long latest = Math.min(second, source.seconds.last());
        double price = second - latest > Market.MAX_BEHIND
                ? Double.NaN : source.seconds.price(latest);
        return rates.isInverseSource(source.pair) ? 1 / price : price;
    }

    /** How much that changed from the start of the window to its end, as a fraction. */
    double rateChange(WatchedPair pair, long from, long end) {
        return pair.dollarPair || pair.rateSource == pair
                ? 0 : rateAt(pair, end - 1) / rateAt(pair, from - 1) - 1;
    }
}

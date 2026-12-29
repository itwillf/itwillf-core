package com.itwillf.core.detect;

import com.itwillf.core.market.Instrument;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * What the quote currencies of one exchange are worth in dollars, from its own pairs. Not
 * thread-safe.
 *
 * <p>The rate of BTC comes from the largest pair such as BTC/USDT. A currency without one, such as
 * TRY, takes it from the largest pair such as USDT/TRY.
 */
public final class UsdRates {

    private static final long MAX_AGE_MS = 60_000;

    private final Set<String> dollars;
    /** The rate of each quote currency that has a source. */
    private Map<String, Rate> rates = Map.of();
    private Map<Instrument, Rate> bySource = Map.of();

    public UsdRates(Set<String> dollars) {
        this.dollars = Set.copyOf(dollars);
    }

    /**
     * The pairs to take rates from; call when pairs or their volumes change. A rate stays until
     * its new source has a price.
     *
     * @param volume24h in the quote currency or in dollars
     */
    public void choose(Map<Instrument, Double> volume24h) {
        Map<String, Instrument> direct = new HashMap<>();
        Map<String, Instrument> inverse = new HashMap<>();
        for (Instrument pair : volume24h.keySet()) {
            boolean dollarBase = dollars.contains(pair.base());
            boolean dollarQuote = dollars.contains(pair.quote());
            if (dollarQuote && !dollarBase) {
                direct.merge(pair.base(), pair, (one, other) -> larger(one, other, volume24h));
            } else if (dollarBase && !dollarQuote) {
                inverse.merge(pair.quote(), pair, (one, other) -> larger(one, other, volume24h));
            }
        }
        Map<String, Rate> newRates = new HashMap<>();
        Map<Instrument, Rate> newBySource = new HashMap<>();
        for (Instrument pair : volume24h.keySet()) {
            String quote = pair.quote();
            boolean isInverse = !direct.containsKey(quote);
            Instrument source = isInverse ? inverse.get(quote) : direct.get(quote);
            if (source == null || newRates.containsKey(quote)) {
                continue;
            }
            Rate rate = rates.getOrDefault(quote, new Rate());
            rate.inverse = isInverse;
            rate.source = source;
            newRates.put(quote, rate);
            newBySource.put(source, rate);
        }
        rates = newRates;
        bySource = newBySource;
    }

    /** The last price of any pair. A price of 0, as in a bar without trades, is ignored. */
    public void price(Instrument pair, double price, long timeMs) {
        Rate rate = bySource.get(pair);
        if (rate != null && price > 0) {
            rate.dollars = rate.inverse ? 1 / price : price;
            rate.timeMs = timeMs;
        }
    }

    /** Dollars for one unit; NaN if unknown or older than 60 s. */
    public double rate(String quote, long nowMs) {
        if (dollars.contains(quote)) {
            return 1;
        }
        Rate rate = rates.get(quote);
        return rate == null || nowMs - rate.timeMs > MAX_AGE_MS ? Double.NaN : rate.dollars;
    }

    /** The pair that this currency's rate comes from. Null if it has none, as dollars. */
    Instrument source(String quote) {
        Rate rate = rates.get(quote);
        return rate == null ? null : rate.source;
    }

    /** True if this pair, such as USDT/TRY, is where its own quote currency's rate comes from. */
    public boolean isInverseSource(Instrument pair) {
        Rate rate = bySource.get(pair);
        return rate != null && rate.inverse;
    }

    /** Equal volumes are told apart by symbol, so that the choice does not change by chance. */
    private static Instrument larger(Instrument one, Instrument other,
                                     Map<Instrument, Double> volumes) {
        int order = Double.compare(volumes.get(one), volumes.get(other));
        if (order == 0) {
            order = other.symbol().compareTo(one.symbol());
        }
        return order > 0 ? one : other;
    }

    private static final class Rate {
        /** Whether its source is a pair such as USDT/TRY. */
        boolean inverse;
        Instrument source;
        double dollars = Double.NaN;
        long timeMs;
    }
}

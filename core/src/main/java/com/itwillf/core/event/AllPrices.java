package com.itwillf.core.event;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The prices of all exchanges as one. Coins are named by their key. Prices are for one unit of the
 * coin after renames, so that 1000CAT and CAT cost the same. Not thread-safe.
 */
public final class AllPrices implements Prices {

    private final Map<String, Source> byExchange;
    private final CoinIdentity identity;

    /** What {@code liquid()} was on each exchange when the fields below were made of it. */
    private final Map<String, Map<String, Instrument>> seen = new HashMap<>();
    private long seenVersion = -1;
    /** The largest first. */
    private Map<String, List<Instrument>> liquidPairs = Map.of();
    private Set<String> cryptoMarket = Set.of();
    /** Of the coins that were asked for. */
    private final Map<String, Set<Instrument>> pairs = new HashMap<>();
    private final Map<String, Instrument> liquid = new Liquid();

    /**
     * One exchange. Its prices name a coin by its base there, as in 1000CAT.
     *
     * @param isInUse false while the exchange makes no detections yet. Then its prices can be read,
     *                but none of its pairs counts as evaluated, as liquid or as part of the market
     */
    public record Source(Prices prices, CoinTable coins, boolean isInUse) {
    }

    public AllPrices(Map<String, Source> byExchange, CoinIdentity identity) {
        this.byExchange = new LinkedHashMap<>(byExchange);
        this.identity = identity;
    }

    @Override
    public double price(Instrument pair) {
        Source source = sourceOf(pair);
        return source.prices().price(pair) / source.coins().units(pair.base());
    }

    @Override
    public double priceAt(Instrument pair, long ms) {
        Source source = sourceOf(pair);
        return source.prices().priceAt(pair, ms) / source.coins().units(pair.base());
    }

    @Override
    public double buyVolume(Instrument pair, long fromMs, long toMs) {
        return sourceOf(pair).prices().buyVolume(pair, fromMs, toMs);
    }

    @Override
    public double volume(Instrument pair, long fromMs, long toMs) {
        return sourceOf(pair).prices().volume(pair, fromMs, toMs);
    }

    @Override
    public double dayVolume(Instrument pair) {
        return sourceOf(pair).prices().dayVolume(pair);
    }

    @Override
    public boolean isEvaluated(Instrument pair) {
        Source source = sourceOf(pair);
        return source.isInUse() && source.prices().isEvaluated(pair);
    }

    @Override
    public boolean canDetect(Instrument pair) {
        Source source = sourceOf(pair);
        return source.isInUse() && source.prices().canDetect(pair);
    }

    @Override
    public Set<Instrument> pairsOf(String coin) {
        refresh();
        return pairs.computeIfAbsent(coin, this::findPairs);
    }

    /**
     * Of each coin, the largest pair of any exchange whose price is known now. If none is, the
     * largest. Looks at the prices when it is asked for a coin.
     */
    @Override
    public Map<String, Instrument> liquid() {
        refresh();
        return liquid;
    }

    @Override
    public Set<String> cryptoMarket() {
        refresh();
        return cryptoMarket;
    }

    @Override
    public boolean isNew(String coin) {
        return byExchange.entrySet().stream().allMatch(source ->
                basesOf(coin, source.getKey(), source.getValue().coins()).stream()
                        .allMatch(source.getValue().prices()::isNew));
    }

    private Source sourceOf(Instrument pair) {
        return byExchange.get(pair.exchange());
    }

    /** Exchanges change what is liquid once a minute, together with their pairs. */
    private void refresh() {
        boolean isSame = seenVersion == identity.version();
        for (Map.Entry<String, Source> source : byExchange.entrySet()) {
            Map<String, Instrument> now = source.getValue().prices().liquid();
            // The same object: comparing what is in it every second would be much work.
            isSame &= seen.put(source.getKey(), now) == now;
        }
        if (isSame) {
            return;
        }
        seenVersion = identity.version();
        pairs.clear();
        Map<String, List<Instrument>> newLiquid = new HashMap<>();
        Set<String> newCrypto = new HashSet<>();
        byExchange.forEach((exchange, source) -> {
            if (!source.isInUse()) {
                return;
            }
            seen.get(exchange).forEach((base, pair) ->
                    newLiquid.computeIfAbsent(key(exchange, source, base), key -> new ArrayList<>(1))
                            .add(pair));
            source.prices().cryptoMarket().forEach(base ->
                    newCrypto.add(key(exchange, source, base)));
        });
        newLiquid.values().stream().filter(found -> found.size() > 1).forEach(found -> {
            Map<Instrument, Double> volumes = found.stream()
                    .collect(Collectors.toMap(pair -> pair, this::dayVolume));
            // Equal volumes are told apart by name, so that the choice does not change by chance.
            found.sort(Comparator.comparingDouble((Instrument pair) -> volumes.get(pair)).reversed()
                    .thenComparing(Coins::keyOf));
        });
        liquidPairs = newLiquid;
        cryptoMarket = Set.copyOf(newCrypto);
    }

    private String key(String exchange, Source source, String base) {
        return identity.key(new Listing(exchange, source.coins().ticker(base)));
    }

    private Set<Instrument> findPairs(String coin) {
        Set<Instrument> found = new HashSet<>();
        byExchange.forEach((exchange, source) -> basesOf(coin, exchange, source.coins())
                .forEach(base -> found.addAll(source.prices().pairsOf(base))));
        return Set.copyOf(found);
    }

    /** What this exchange may call the coin with this key: CAT and 1000CAT. */
    private Set<String> basesOf(String key, String exchange, CoinTable coins) {
        Set<String> bases = new HashSet<>();
        for (String first : byExchange.keySet()) {
            // A key is the ticker with the prefix of one of the exchanges, or without any.
            String prefix = Listing.key(first, "");
            if (!key.startsWith(prefix) || key.length() == prefix.length()) {
                continue;
            }
            String ticker = key.substring(prefix.length());
            if (!identity.key(new Listing(exchange, ticker)).equals(key)) {
                continue;
            }
            if (coins.ticker(ticker).equals(ticker)) {
                bases.add(ticker);
            }
            coins.renames().forEach((base, rename) -> {
                if (rename.coin().equals(ticker)) {
                    bases.add(base);
                }
            });
        }
        return bases;
    }

    private Instrument largestKnown(List<Instrument> found) {
        if (found.size() > 1) {
            for (Instrument pair : found) {
                if (price(pair) > 0) {
                    return pair;
                }
            }
        }
        return found.getFirst();
    }

    private final class Liquid extends AbstractMap<String, Instrument> {

        @Override
        public Instrument get(Object coin) {
            List<Instrument> found = liquidPairs.get(coin);
            return found == null ? null : largestKnown(found);
        }

        @Override
        public boolean containsKey(Object coin) {
            return liquidPairs.containsKey(coin);
        }

        @Override
        public Set<Entry<String, Instrument>> entrySet() {
            return liquidPairs.entrySet().stream()
                    .map(of -> Map.entry(of.getKey(), largestKnown(of.getValue())))
                    .collect(Collectors.toUnmodifiableSet());
        }
    }
}

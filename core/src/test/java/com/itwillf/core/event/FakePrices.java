package com.itwillf.core.event;

import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Prices of one exchange as a test sets them. A price holds until the next one. Volumes are per second. */
final class FakePrices implements Prices {

    private static final long REACH_MS = 360_000;
    private static final double BUY_SHARE = 0.6;

    final Map<String, Instrument> liquid = new HashMap<>();
    final Set<String> crypto = new HashSet<>();
    /** Coins of which every pair is a new listing. */
    final Set<String> listed = new HashSet<>();
    /** Of the past day. A pair that is not in it traded a million. */
    final Map<Instrument, Double> dayVolumes = new HashMap<>();
    /** Pairs that are not evaluated. */
    final Set<Instrument> notReady = new HashSet<>();
    /** Pairs that are, but without a whole window. */
    final Set<Instrument> blind = new HashSet<>();
    /** Share of the volume that takers bought. */
    double buyShare = BUY_SHARE;
    private final Map<Instrument, Path> paths = new HashMap<>();
    private final Map<Instrument, String> coins = new HashMap<>();
    private long nowMs;

    private static final class Path {
        final TreeMap<Long, Double> prices = new TreeMap<>();
        final TreeMap<Long, Double> volumes = new TreeMap<>(Map.of(Long.MIN_VALUE, 1_000.0));
        final Set<Long> unknown = new HashSet<>();
        long behindMs;
    }

    void now(long ms) {
        nowMs = ms;
    }

    void watch(String coin, Instrument pair, double price) {
        coins.put(pair, coin);
        paths.computeIfAbsent(pair, p -> new Path()).prices.put(0L, price);
    }

    void unwatch(Instrument pair) {
        coins.remove(pair);
    }

    void set(Instrument pair, long ms, double price) {
        paths.get(pair).prices.put(ms, price);
    }

    void trades(Instrument pair, long fromMs, double perSecond) {
        paths.get(pair).volumes.put(fromMs, perSecond);
    }

    /** The seconds that end after the first and until the second time. */
    void unknown(Instrument pair, long fromMs, long toMs) {
        for (long ms = fromMs + 1_000; ms <= toMs; ms += 1_000) {
            paths.get(pair).unknown.add(ms);
        }
    }

    void behind(Instrument pair, long ms) {
        paths.get(pair).behindMs = ms;
    }

    private long last(Path path) {
        return nowMs - path.behindMs;
    }

    @Override
    public double price(Instrument pair) {
        return coins.containsKey(pair) ? priceAt(pair, last(paths.get(pair))) : Double.NaN;
    }

    @Override
    public double priceAt(Instrument pair, long ms) {
        Path path = paths.get(pair);
        if (!coins.containsKey(pair) || ms > last(path) || ms < last(path) - REACH_MS
                || path.unknown.contains(ms)) {
            return Double.NaN;
        }
        return path.prices.floorEntry(ms).getValue();
    }

    @Override
    public double buyVolume(Instrument pair, long fromMs, long toMs) {
        return volume(pair, fromMs, toMs) * buyShare;
    }

    @Override
    public double volume(Instrument pair, long fromMs, long toMs) {
        Path path = paths.get(pair);
        if (!coins.containsKey(pair) || toMs > last(path) || fromMs < last(path) - REACH_MS) {
            return Double.NaN;
        }
        double sum = 0;
        for (long ms = fromMs + 1_000; ms <= toMs; ms += 1_000) {
            if (path.unknown.contains(ms)) {
                return Double.NaN;
            }
            sum += path.volumes.lowerEntry(ms).getValue();
        }
        return sum;
    }

    @Override
    public double dayVolume(Instrument pair) {
        return coins.containsKey(pair) ? dayVolumes.getOrDefault(pair, 1_000_000.0) : Double.NaN;
    }

    @Override
    public boolean isEvaluated(Instrument pair) {
        return coins.containsKey(pair) && !notReady.contains(pair);
    }

    @Override
    public boolean canDetect(Instrument pair) {
        return isEvaluated(pair) && !blind.contains(pair);
    }

    @Override
    public boolean isNew(String coin) {
        return listed.contains(coin) || !coins.isEmpty() && pairsOf(coin).isEmpty();
    }

    @Override
    public Set<Instrument> pairsOf(String coin) {
        Set<Instrument> pairs = new HashSet<>();
        coins.forEach((pair, of) -> {
            if (of.equals(coin)) {
                pairs.add(pair);
            }
        });
        return pairs;
    }

    @Override
    public Map<String, Instrument> liquid() {
        return Map.copyOf(liquid);
    }

    @Override
    public Set<String> cryptoMarket() {
        return Set.copyOf(crypto);
    }
}

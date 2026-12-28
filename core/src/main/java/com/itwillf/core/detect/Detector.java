package com.itwillf.core.detect;

import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.ToDoubleFunction;

/**
 * Finds the pairs of one exchange that move or trade unusually, compared with their own past day
 * and with the market. Time comes from the seconds themselves. Not thread-safe.
 *
 * <p>Every pair is evaluated when its own connection closes a second, so that a slow connection
 * holds up no other.
 */
public final class Detector {

    private static final long SECOND_MS = 1_000;
    private static final long MINUTE_MS = 60_000;
    private static final Comparator<Detection> STRONGEST_FIRST =
            Comparator.comparingDouble(Detection::strength).reversed()
                    .thenComparing(detection -> detection.pair().symbol());

    private final DetectionSettings settings;
    private final CoinTable coins;
    private final Window[] windows;
    private final UsdRates rates;
    private final Market market;
    private final DollarPrices prices;
    private final Map<Instrument, WatchedPair> pairs = new HashMap<>();
    private final Map<Integer, Connection> connections = new HashMap<>();
    /** Whose normals are to be worked out before anything else. */
    private final List<WatchedPair> justReady = new ArrayList<>();
    private final Normal[] typical;
    private int created;
    private long nextMinuteMs = Long.MIN_VALUE;

    /** The pairs of a connection, as long as its seconds come with the same set. */
    private record Connection(Set<Instrument> set, WatchedPair[] pairs) {
    }

    public Detector(DetectionSettings settings, CoinTable coins) {
        this.settings = settings;
        this.coins = coins;
        windows = settings.windows().toArray(Window[]::new);
        rates = new UsdRates(coins.dollars());
        market = new Market(windows.length);
        prices = new DollarPrices(pairs, rates);
        typical = new Normal[windows.length];
    }

    public void history(BarChunk chunk) {
        for (Instrument pair : chunk.pairs()) {
            watched(pair).add(chunk);
        }
    }

    /** These pairs may be evaluated from now on. A new listing comes with its first minute. */
    public void ready(Map<Instrument, OptionalLong> listedAtMs) {
        listedAtMs.forEach((pair, listed) -> {
            WatchedPair watched = watched(pair);
            watched.ready(listed.orElse(-1));
            justReady.add(watched);
        });
    }

    /** A second that was closed before turned out to be incomplete. */
    public void unknown(Instrument pair, long startMs) {
        WatchedPair watched = pairs.get(pair);
        if (watched != null) {
            watched.unknown(startMs);
        }
    }

    /** Follows what this detector learns. */
    public Prices prices() {
        return prices;
    }

    /** What is unusual among the pairs of this second's connection, strongest first. */
    public List<Detection> closed(ClosedSecond closed) {
        long second = Math.floorDiv(closed.startMs(), SECOND_MS);
        long endMs = (second + 1) * SECOND_MS;
        WatchedPair[] watched = watched(closed);
        for (WatchedPair pair : watched) {
            add(pair, closed, second, endMs);
        }
        refreshNormals(watched, endMs);
        market.closed(second);

        List<Detection> detections = new ArrayList<>();
        for (WatchedPair pair : watched) {
            // Otherwise another connection has delivered this second of it already.
            if (pair.connection == closed.connection() && pair.seconds.last() == second) {
                Detection detection = evaluate(pair, second);
                if (detection != null) {
                    detections.add(detection);
                }
            }
        }
        detections.sort(STRONGEST_FIRST);
        return detections;
    }

    private WatchedPair watched(Instrument pair) {
        return pairs.computeIfAbsent(pair,
                p -> new WatchedPair(p, created++, settings.windows(), coins));
    }

    private WatchedPair[] watched(ClosedSecond closed) {
        Connection known = connections.get(closed.connection());
        if (known != null && known.set == closed.pairs()) {
            return known.pairs;
        }
        WatchedPair[] watched = closed.pairs().stream().map(this::watched)
                .toArray(WatchedPair[]::new);
        connections.put(closed.connection(), new Connection(closed.pairs(), watched));
        if (known != null) {
            for (WatchedPair pair : known.pairs) {
                if (pair.connection == closed.connection()
                        && !closed.pairs().contains(pair.pair)) {
                    pair.connection = WatchedPair.NOWHERE;
                }
            }
        }
        return watched;
    }

    private void add(WatchedPair pair, ClosedSecond closed, long second, long endMs) {
        Bar bar = closed.traded().get(pair.pair);
        if (bar == null && !closed.unknown().contains(pair.pair)) {
            bar = Bar.NONE;
        }
        if (pair.add(second, bar)) {
            pair.connection = closed.connection();
            if (bar != null && bar.trades() > 0) {
                rates.price(pair.pair, bar.close(), endMs);
            }
        }
    }

    // What changes slowly

    private void refreshNormals(WatchedPair[] watched, long nowMs) {
        if (!justReady.isEmpty()) {
            // All of them, whatever their connection, since the market is made of them.
            justReady.forEach(pair -> pair.refresh(nowMs));
            justReady.forEach(pair -> pair.blend(typical, nowMs));
            justReady.clear();
            nextMinuteMs = Long.MIN_VALUE;
        }
        for (WatchedPair pair : watched) {
            if (pair.isRefreshDue(nowMs)) {
                pair.refresh(nowMs);
                pair.blend(typical, nowMs);
            }
        }
        if (nowMs >= nextMinuteMs) {
            nextMinuteMs = (Math.floorDiv(nowMs, MINUTE_MS) + 1) * MINUTE_MS;
            pairs.values().removeIf(pair -> pair.isForgotten(nowMs));
            Collection<WatchedPair> liquid = findCoins();
            findTypical(liquid, nowMs);
        }
    }

    /** Which pairs give the rates, which are liquid, and which make up the market. */
    private Collection<WatchedPair> findCoins() {
        Map<Instrument, Double> volumes = new HashMap<>();
        for (WatchedPair pair : pairs.values()) {
            if (pair.connection != WatchedPair.NOWHERE) {
                volumes.put(pair.pair, pair.dayVolume());
            }
        }
        rates.choose(volumes);

        Map<String, Set<Instrument>> byCoin = new HashMap<>();
        Map<String, WatchedPair> liquid = new HashMap<>();
        for (Instrument instrument : volumes.keySet()) {
            WatchedPair pair = pairs.get(instrument);
            Instrument source = rates.source(instrument.quote());
            pair.rateSource = source == null ? null : pairs.get(source);
            pair.coin = rates.isInverseSource(instrument)
                    ? instrument.base() + "/" + instrument.quote() : instrument.base();
            byCoin.computeIfAbsent(pair.coin, coin -> new HashSet<>()).add(instrument);
            if (pair.dollarPair && pair.dayVolume() >= settings.minDayVolumeUsd()) {
                liquid.merge(pair.coin, pair, Detector::larger);
            }
        }
        List<WatchedPair> crypto = new ArrayList<>();
        List<WatchedPair> stocks = new ArrayList<>();
        for (WatchedPair pair : liquid.values()) {
            if (pair.reference instanceof Reference.CryptoMarket) {
                crypto.add(pair);
            } else if (pair.reference instanceof Reference.Stocks) {
                stocks.add(pair);
            }
        }
        market.coins(crypto, stocks);
        prices.coins(byCoin, liquid, crypto);
        return liquid.values();
    }

    /** Equal volumes are told apart by symbol, so that the choice does not change by chance. */
    private static WatchedPair larger(WatchedPair one, WatchedPair other) {
        int order = Double.compare(one.dayVolume(), other.dayVolume());
        if (order == 0) {
            order = other.pair.symbol().compareTo(one.pair.symbol());
        }
        return order > 0 ? one : other;
    }

    /** The median of each number over the liquid coins that have a day of their own. */
    private void findTypical(Collection<WatchedPair> liquid, long nowMs) {
        for (int i = 0; i < windows.length; i++) {
            List<Normal> normals = new ArrayList<>(liquid.size());
            for (WatchedPair pair : liquid) {
                Normal normal = pair.ownNormal(i, nowMs);
                if (normal != null) {
                    normals.add(normal);
                }
            }
            typical[i] = normals.isEmpty() ? null : new Normal(
                    median(normals, Normal::priceSpread),
                    Double.NaN,
                    median(normals, Normal::typicalLog),
                    median(normals, Normal::volumeSpread));
        }
        for (WatchedPair pair : pairs.values()) {
            if (pair.needsTypical(nowMs)) {
                pair.blend(typical, nowMs);
            }
        }
    }

    private static double median(List<Normal> normals, ToDoubleFunction<Normal> number) {
        return Market.medianOf(normals.stream().mapToDouble(number).toArray(), normals.size());
    }

    // Every second

    /** Its strongest window. Null if there is no confirmed detection. */
    private Detection evaluate(WatchedPair pair, long second) {
        long endMs = (second + 1) * SECOND_MS;
        double rate = pair.isReady() ? rates.rate(pair.pair.quote(), endMs) : Double.NaN;
        // False if there is no rate.
        boolean isLargeEnough = pair.dayVolume() * rate >= settings.minDayVolumeUsd();
        Market.Moment moment = isLargeEnough ? market.at(second) : null;
        if (moment == null) {
            pair.endStreaks();
            return null;
        }
        Detection strongest = null;
        for (int i = 0; i < windows.length; i++) {
            Detection detection = evaluate(pair, i, second, rate, moment);
            if (detection != null
                    && (strongest == null || detection.strength() > strongest.strength())) {
                strongest = detection;
            }
        }
        return strongest;
    }

    private Detection evaluate(WatchedPair pair, int i, long second, double rate,
                               Market.Moment moment) {
        Window window = windows[i];
        PairWindows seconds = pair.seconds;
        long end = second + 1;
        long from = end - window.seconds();
        Normal normal = pair.normal(i);
        if (normal == null || !pair.isWhole(i, second)
                || seconds.trades(from, end) < settings.minWindowTrades()
                || seconds.volume(from, end) * rate < settings.minWindowVolumeUsd()) {
            pair.endStreaks(i);
            return null;
        }
        double rateChange = prices.rateChange(pair, from, end);
        double change = (1 + seconds.change(from, end)) * (1 + rateChange) - 1;
        double expected = expectedChange(pair, i, second, moment);
        if (Double.isNaN(change) || Double.isNaN(expected)) {
            pair.endStreaks(i);
            return null;
        }

        int direction = change < 0 ? -1 : 1;
        double priceScore = Math.max(0, direction * (change - expected)
                / Math.max(window.priceFloor(),
                        Math.max(normal.priceSpread(), expectedSpread(pair, i, moment))));
        double multiple = pair.multiple(i, second);
        double volumeScore = Double.isNaN(multiple)
                ? 0 : volumeScore(pair, i, multiple, normal, moment);

        double minMove = pair.leader ? window.minMoveLeader() : window.minMove();
        boolean moved = priceScore > 0 && direction * change >= minMove
                && (!(pair.reference instanceof Reference.Coin)
                        || direction * (change - expected) >= minMove)
                && !startsAtStrayPrice(seconds, from, end, rateChange, direction, minMove);
        boolean busy = volumeScore > 0 && multiple >= settings.minVolumeMultiple();
        Streak priceStreak = follow(pair, pair.priceStreaks[i], moved, direction, from, end);
        Streak volumeStreak = follow(pair, pair.volumeStreaks[i], busy, 0, from, end);
        boolean price = priceStreak.isConfirmed();
        boolean volume = volumeStreak.isConfirmed();
        if (!price && !volume) {
            return null;
        }
        if (!price && direction * change >= minMove) {
            // It may come from a stray trade, which must not make a volume detection stronger.
            priceScore = 0;
        }
        double strength = window.factor() * (Math.max(priceScore, volumeScore)
                + Math.min(priceScore, volumeScore) / 2);
        // A volume may have been unusual for long before the price moved.
        Streak streak = price ? priceStreak : volumeStreak;
        long endMs = end * SECOND_MS;
        return new Detection(pair.pair, pair.coin, window.seconds(),
                (streak.since() + 1 - window.seconds()) * SECOND_MS, endMs, streak.startPrice(),
                change, price, volume, priceScore, volumeScore, strength, multiple,
                seconds.buyVolume(from, end) / seconds.volume(from, end), pair.dollarPair,
                pair.listedAtMs(endMs));
    }

    private Streak follow(WatchedPair pair, Streak streak, boolean met, int direction, long from,
                          long end) {
        if (!met) {
            streak.end();
            return streak;
        }
        if (!streak.goesOn(direction)) {
            streak.begin(end - 1, direction,
                    pair.seconds.startPrice(from, end) * prices.rateAt(pair, from - 1));
        }
        streak.confirm(end - 1, settings.confirmSeconds(), pair.seconds);
        return streak;
    }

    /**
     * A stray trade before the window, with none after it for some seconds, looks like a move the
     * other way for as long.
     */
    private static boolean startsAtStrayPrice(PairWindows seconds, long from, long end,
                                              double rateChange, int direction, double minMove) {
        double other = seconds.price(end - 1) / seconds.otherStartPrice(from, end)
                * (1 + rateChange) - 1;
        return direction * other < minMove;
    }

    /** What the pair is compared with. NaN if that cannot be told now. */
    private double expectedChange(WatchedPair pair, int i, long second, Market.Moment moment) {
        return switch (pair.reference) {
            case Reference.CryptoMarket crypto -> moment.crypto.change[i];
            case Reference.Stocks stocks -> moment.stocks.change[i];
            case Reference.Nothing nothing -> 0;
            case Reference.Coin tracked -> {
                WatchedPair coin = prices.liquidPair(tracked.coin());
                if (coin == null) {
                    yield tracked.leverage() * group(pair, moment).change[i];
                }
                long latest = Math.min(second, coin.seconds.last());
                yield second - latest > Market.MAX_BEHIND
                        ? Double.NaN : tracked.leverage() * coin.change(i, latest);
            }
        };
    }

    private double expectedSpread(WatchedPair pair, int i, Market.Moment moment) {
        return switch (pair.reference) {
            case Reference.CryptoMarket crypto -> moment.crypto.changeSpread[i];
            case Reference.Stocks stocks -> moment.stocks.changeSpread[i];
            case Reference.Nothing nothing -> 0;
            case Reference.Coin tracked -> {
                WatchedPair coin = prices.liquidPair(tracked.coin());
                Normal normal = coin == null ? null : coin.normal(i);
                double spread = coin == null ? group(pair, moment).changeSpread[i]
                        : normal == null ? 0 : normal.priceSpread();
                yield Math.abs(tracked.leverage()) * spread;
            }
        };
    }

    /** The coins it belongs with. A tracker belongs with the coin that it tracks. */
    private Market.Group group(WatchedPair pair, Market.Moment moment) {
        boolean isStock = switch (pair.reference) {
            case Reference.Stocks stocks -> true;
            case Reference.Coin tracked -> coins.stocks().contains(tracked.coin());
            default -> false;
        };
        return isStock ? moment.stocks : moment.crypto;
    }

    private double volumeScore(WatchedPair pair, int i, double multiple, Normal normal,
                               Market.Moment moment) {
        double deviation = pair.volumeDeviation(i, multiple);
        double spread = Math.max(normal.volumeSpread(), settings.volumeFloor());
        if (!pair.leader) {
            Market.Group group = group(pair, moment);
            deviation -= group.volume[i];
            spread = Math.max(spread, group.volumeSpread[i]);
        }
        return Math.max(0, deviation / spread);
    }
}

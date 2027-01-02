package com.itwillf.core.detect;

import com.itwillf.core.coin.Quote;
import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.IntStream;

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
    /** More than a feed may run behind before its connection counts as lost. */
    private static final long RECENT_MS = 15_000;
    private static final Quote NO_QUOTE = new Quote(Double.NaN, 0);
    private static final Comparator<Detection> STRONGEST_FIRST =
            Comparator.comparingDouble(Detection::strength).reversed()
                    .thenComparing(detection -> detection.pair().symbol());

    private final DetectionSettings settings;
    private final CoinTable coins;
    private final Window[] windows;
    /** The numbers of the windows. */
    private final int[] longestFirst;
    private final UsdRates rates;
    private final Market market;
    private final DollarPrices prices;
    private final Map<Instrument, WatchedPair> pairs = new HashMap<>();
    private final Map<Integer, Connection> connections = new HashMap<>();
    /** Whose normals are to be worked out before anything else. */
    private final List<WatchedPair> justReady = new ArrayList<>();
    private final CoinSurvey survey;
    private long nextMinuteMs = Long.MIN_VALUE;

    /** The pairs of a connection, as long as its seconds come with the same set. */
    private record Connection(Set<Instrument> set, WatchedPair[] pairs) {
    }

    /**
     * @param stocksFrom compares stocks with this one's if it has fewer than 5 liquid ones; or null.
     *                   It has the same windows and runs on the same thread
     */
    public Detector(DetectionSettings settings, CoinTable coins, Detector stocksFrom) {
        this.settings = settings;
        this.coins = coins;
        windows = settings.windows().toArray(Window[]::new);
        longestFirst = IntStream.range(0, windows.length).boxed()
                .sorted(Comparator.comparingInt((Integer i) -> windows[i].seconds()).reversed())
                .mapToInt(Integer::intValue).toArray();
        rates = new UsdRates(coins.dollars());
        if (stocksFrom != null && !stocksFrom.settings.windows().equals(settings.windows())) {
            throw new IllegalArgumentException("the windows of the two detectors differ");
        }
        market = new Market(windows.length, stocksFrom == null ? null : stocksFrom.market);
        prices = new DollarPrices(pairs, rates);
        survey = new CoinSurvey(settings, pairs, rates, market, prices);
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

    /**
     * What each ticker costs, after renames, by its largest pair whose price is known. NaN if none
     * is. All pairs are looked at, so this is not for every second.
     */
    public Map<String, Quote> quotes() {
        long newestMs = pairs.values().stream().mapToLong(pair -> pair.seconds.last()).max()
                .orElse(0) * SECOND_MS;
        Set<String> shared = sharedTickers();
        Map<String, Quote> quotes = new HashMap<>();
        prices.byCoin().forEach((coin, of) -> {
            String ticker = coins.ticker(coin);
            quotes.put(ticker, shared.contains(ticker) ? NO_QUOTE
                    : quote(of, coins.units(coin), newestMs));
        });
        return quotes;
    }

    private Quote quote(Set<Instrument> of, double units, long newestMs) {
        return of.stream()
                .filter(pair -> prices.price(pair) > 0
                        && pairs.get(pair).isKnownSince(newestMs - RECENT_MS))
                .min(Comparator.comparingDouble(prices::dayVolume).reversed()
                        .thenComparing(Instrument::symbol))
                .map(pair -> new Quote(prices.price(pair) / units, pairs.get(pair).lastTradedMs()))
                .orElse(NO_QUOTE);
    }

    /**
     * Those that several coins have after renames, as when a coin is renamed to one that is listed
     * too. Nobody can tell which of them another exchange means, so they have no quote.
     */
    public Set<String> sharedTickers() {
        Set<String> seen = new HashSet<>();
        Set<String> shared = new HashSet<>();
        for (String coin : prices.byCoin().keySet()) {
            String ticker = coins.ticker(coin);
            if (!seen.add(ticker)) {
                shared.add(ticker);
            }
        }
        return Set.copyOf(shared);
    }

    /**
     * The share of the ready pairs whose newest second is known and ended at most 15 s before
     * this. 0 if there are none.
     */
    public double knownShare(long nowMs) {
        int ready = 0;
        int known = 0;
        for (WatchedPair pair : pairs.values()) {
            if (pair.isReady() && pair.isWatched()) {
                ready++;
                if (pair.isKnownSince(nowMs - RECENT_MS)) {
                    known++;
                }
            }
        }
        return ready == 0 ? 0 : (double) known / ready;
    }

    /** What is unusual among the pairs of this second's connection, strongest first. */
    public List<Detection> closed(ClosedSecond closed) {
        long second = Math.floorDiv(closed.startMs(), SECOND_MS);
        long endMs = (second + 1) * SECOND_MS;
        WatchedPair[] watched = watched(closed);
        // Few pairs trade in a second, so this is far less work than to look up every pair.
        closed.traded().forEach((traded, bar) -> {
            WatchedPair pair = pairs.get(traded);
            if (pair != null) {
                pair.setTraded(second, bar);
            }
        });
        for (WatchedPair pair : watched) {
            add(pair, closed, second, endMs);
        }
        refreshNormals(watched, endMs);
        List<Detection> detections = new ArrayList<>();
        if (watched.length == 0) {
            return detections;
        }
        boolean isComparable = market.closed(second);
        for (WatchedPair pair : watched) {
            // Otherwise another connection has delivered this second of it already.
            if (pair.connection == closed.connection() && pair.seconds.last() == second) {
                Detection detection = evaluate(pair, second, isComparable);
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
                p -> new WatchedPair(p, settings.windows(), coins, survey.typical()));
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
        Bar bar = pair.takeTraded(second);
        if (bar == null && (closed.unknown().isEmpty() || !closed.unknown().contains(pair.pair))) {
            bar = Bar.NONE;
        }
        if (pair.add(second, bar)) {
            if (pair.connection == WatchedPair.NOWHERE) {
                // The market should not go on without its coins until the next minute.
                nextMinuteMs = Long.MIN_VALUE;
            }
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
            justReady.clear();
            nextMinuteMs = Long.MIN_VALUE;
        }
        for (WatchedPair pair : watched) {
            if (pair.isRefreshDue(nowMs)) {
                pair.refresh(nowMs);
            }
        }
        if (nowMs >= nextMinuteMs) {
            nextMinuteMs = (Math.floorDiv(nowMs, MINUTE_MS) + 1) * MINUTE_MS;
            survey.run(nowMs);
        }
    }

    // Every second

    /** Dollars for one unit of its quote currency; NaN if unknown. */
    private double rate(WatchedPair pair, long nowMs) {
        return pair.dollarPair ? 1 : rates.rate(pair.pair.quote(), nowMs);
    }

    /** False if there is no rate. */
    private boolean isLargeEnough(WatchedPair pair, double rate) {
        return pair.dayVolume() * rate >= settings.minDayVolumeUsd();
    }

    /** Its strongest window. Null if there is no confirmed detection. */
    private Detection evaluate(WatchedPair pair, long second, boolean isComparable) {
        long endMs = (second + 1) * SECOND_MS;
        double rate = pair.isReady() ? rate(pair, endMs) : Double.NaN;
        if (!isComparable || !isLargeEnough(pair, rate)) {
            pair.endStreaks();
            return null;
        }
        Detection strongest = null;
        boolean isQuiet = false;
        for (int i : longestFirst) {
            if (isQuiet || !pair.isWhole(i, second)) {
                pair.endStreaks(i);
                continue;
            }
            // If a window traded too little, so did every shorter one.
            isQuiet = !tradesEnough(pair.seconds, second + 1 - windows[i].seconds(), second + 1, rate);
            if (isQuiet || pair.normal(i) == null) {
                pair.endStreaks(i);
                continue;
            }
            Detection detection = evaluate(pair, i, second);
            // Of two that are equal, the shorter one.
            if (detection != null
                    && (strongest == null || detection.strength() >= strongest.strength())) {
                strongest = detection;
            }
        }
        return strongest;
    }

    private boolean tradesEnough(PairWindows seconds, long from, long end, double rate) {
        return seconds.trades(from, end) >= settings.minWindowTrades()
                && seconds.volume(from, end) * rate >= settings.minWindowVolumeUsd();
    }

    /** One whole window that has a normal and traded enough. */
    private Detection evaluate(WatchedPair pair, int i, long second) {
        Window window = windows[i];
        PairWindows seconds = pair.seconds;
        long end = second + 1;
        long from = end - window.seconds();
        Normal normal = pair.normal(i);
        double rateChange = prices.rateChange(pair, from, end);
        double change = (1 + seconds.change(from, end)) * (1 + rateChange) - 1;
        double multiple = pair.multiple(i, second);
        int direction = change < 0 ? -1 : 1;
        double minMove = pair.leader ? window.minMoveLeader() : window.minMove();
        if (Double.isNaN(change)
                || direction * change < minMove && !(multiple >= settings.minVolumeMultiple())) {
            // Whatever the market does, this is no detection. That is so nearly always.
            pair.endStreaks(i);
            return null;
        }
        double expected = expectedChange(pair, i, second);
        if (Double.isNaN(expected)) {
            pair.endStreaks(i);
            return null;
        }

        double priceSpread = Math.max(pair.leader ? window.priceFloorLeader() : window.priceFloor(),
                Math.max(normal.priceSpread(), expectedSpread(pair, i)));
        double priceScore = Math.max(0, direction * (change - expected) / priceSpread);
        double volumeScore = Double.isNaN(multiple)
                ? 0 : volumeScore(pair, i, multiple, normal);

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
        if (!price) {
            // A larger change may come from a stray trade, which must not make a volume detection
            // stronger. Nor must what others did while this pair hardly moved.
            priceScore = direction * change >= minMove
                    ? 0 : Math.min(priceScore, direction * change / priceSpread);
        }
        double strength = window.factor() * Detection.combined(priceScore, volumeScore);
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
            pair.streaksMayRun();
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
    private double expectedChange(WatchedPair pair, int i, long second) {
        return switch (pair.reference) {
            case Reference.CryptoMarket crypto -> market.crypto.change(i);
            case Reference.Stocks stocks -> market.stocks.change(i);
            case Reference.Nothing nothing -> 0;
            case Reference.Coin tracked -> {
                WatchedPair coin = prices.liquidPair(tracked.coin());
                if (coin == null) {
                    yield tracked.leverage() * group(pair).change(i);
                }
                long latest = Math.min(second, coin.seconds.last());
                yield second - latest > Market.MAX_BEHIND
                        ? Double.NaN : tracked.leverage() * coin.change(i, latest);
            }
        };
    }

    private double expectedSpread(WatchedPair pair, int i) {
        return switch (pair.reference) {
            case Reference.CryptoMarket crypto -> market.crypto.changeSpread(i);
            case Reference.Stocks stocks -> market.stocks.changeSpread(i);
            case Reference.Nothing nothing -> 0;
            case Reference.Coin tracked -> {
                WatchedPair coin = prices.liquidPair(tracked.coin());
                Normal normal = coin == null ? null : coin.normal(i);
                double spread = coin == null ? group(pair).changeSpread(i)
                        : normal == null ? 0 : normal.priceSpread();
                yield Math.abs(tracked.leverage()) * spread;
            }
        };
    }

    /** The coins it belongs with. A tracker belongs with the coin that it tracks. */
    private Market.Group group(WatchedPair pair) {
        boolean isStock = switch (pair.reference) {
            case Reference.Stocks stocks -> true;
            case Reference.Coin tracked -> coins.stocks().contains(tracked.coin());
            default -> false;
        };
        return isStock ? market.stocks : market.crypto;
    }

    private double volumeScore(WatchedPair pair, int i, double multiple, Normal normal) {
        double deviation = pair.volumeDeviation(i, multiple);
        double spread = Math.max(normal.volumeSpread(), settings.volumeFloor());
        if (!pair.leader) {
            Market.Group group = group(pair);
            deviation -= group.volume(i);
            spread = Math.max(spread, group.volumeSpread(i));
        }
        // 0 if nobody can tell what the market did.
        return deviation > 0 ? settings.volumeFactor() * deviation / spread : 0;
    }
}

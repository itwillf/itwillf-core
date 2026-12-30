package com.itwillf.core.detect;

import static com.itwillf.core.detect.Trading.pair;

import com.itwillf.core.detect.CoinTable.Tracker;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Trade;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.IntFunction;

/** A detector that watches 60 ordinary coins, BTC and ETH, and whatever a test adds. */
final class TradingFloor {

    static final Instrument BTC = pair("BTC", "USDT");
    static final Instrument ETH = pair("ETH", "USDT");
    static final Instrument COIN = coin(7);
    static final CoinTable COINS = new CoinTable(Set.of("USDT", "USDC"), Set.of("EUR"),
            Set.of("S1B", "S2B", "S3B", "S4B", "S5B", "S6B", "S7B", "S8B", "S9B", "S10B"),
            Map.of("WBTC", new Tracker("BTC", 1), "S1X", new Tracker("S1B", 3)),
            Map.of());
    /** Dollars in a usual second. */
    static final double VOLUME = 600;

    final Trading trading = new Trading(1);
    final Detector detector;
    /** Pairs on other connections than 0. */
    final Map<Instrument, Integer> connections = new HashMap<>();
    /** How many seconds a connection runs behind. */
    final Map<Integer, Integer> lag = new HashMap<>();
    /** Pairs whose bars a test gives itself, by the seconds since it said so. */
    private final Map<Instrument, IntFunction<Bar>> scripts = new HashMap<>();
    private final Map<Instrument, Long> scriptedSince = new HashMap<>();
    final Set<Instrument> unknown = new HashSet<>();
    final Set<Instrument> dropped = new HashSet<>();
    private final Map<Integer, List<ClosedSecond>> waiting = new HashMap<>();

    TradingFloor() {
        this(TestSettings.DEFAULT);
    }

    TradingFloor(DetectionSettings settings) {
        this(settings, null);
    }

    /** @param stocksFrom of another exchange; or null */
    TradingFloor(DetectionSettings settings, Detector stocksFrom) {
        detector = new Detector(settings, COINS, stocksFrom);
        trading.add(BTC, 50_000, 100 * VOLUME).add(ETH, 3_000, 50 * VOLUME);
        for (int i = 1; i <= 60; i++) {
            trading.add(coin(i), i, VOLUME);
        }
    }

    static Instrument coin(int number) {
        return pair("C" + number, "USDT");
    }

    /** With a day of history for every pair, and the longest window filled. */
    TradingFloor open() {
        trading.history(trading.pairs(), 24 * 60 + 15).forEach(detector::history);
        ready(trading.pairs());
        run(310);
        return this;
    }

    void ready(Set<Instrument> pairs) {
        Map<Instrument, OptionalLong> ready = new HashMap<>();
        pairs.forEach(pair -> ready.put(pair, OptionalLong.empty()));
        detector.ready(ready);
    }

    void script(Instrument pair, IntFunction<Bar> bars) {
        scripts.put(pair, bars);
        scriptedSince.put(pair, trading.nowMs());
    }

    List<Detection> run(int seconds) {
        List<Detection> detections = new ArrayList<>();
        for (int i = 0; i < seconds; i++) {
            long startMs = trading.nowMs();
            List<Trade> trades = trading.next();
            Map<Integer, Set<Instrument>> pairs = new HashMap<>();
            for (Instrument pair : trading.pairs()) {
                if (!dropped.contains(pair)) {
                    pairs.computeIfAbsent(connections.getOrDefault(pair, 0), c -> new HashSet<>())
                            .add(pair);
                }
            }
            pairs.forEach((connection, of) -> {
                Set<Instrument> missing = new HashSet<>(unknown);
                missing.retainAll(of);
                ClosedSecond second = scripted(
                        Trading.closed(connection, startMs, of, trades, missing));
                waiting.computeIfAbsent(connection, c -> new ArrayList<>()).add(second);
            });
            waiting.keySet().stream().sorted().forEach(connection -> {
                List<ClosedSecond> open = waiting.get(connection);
                while (open.size() > lag.getOrDefault(connection, 0)) {
                    detections.addAll(detector.closed(open.removeFirst()));
                }
            });
        }
        return detections;
    }

    private ClosedSecond scripted(ClosedSecond second) {
        Map<Instrument, Bar> traded = new HashMap<>(second.traded());
        scripts.forEach((pair, bars) -> {
            if (second.pairs().contains(pair) && !second.unknown().contains(pair)) {
                Bar bar = bars.apply((int) ((second.startMs() - scriptedSince.get(pair)) / 1_000));
                traded.remove(pair);
                if (bar != Bar.NONE) {
                    traded.put(pair, bar);
                }
            }
        });
        return new ClosedSecond(second.exchange(), second.connection(), second.startMs(),
                second.pairs(), traded, second.unknown());
    }
}

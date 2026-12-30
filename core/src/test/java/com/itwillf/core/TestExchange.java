package com.itwillf.core;

import static com.itwillf.core.detect.Trading.pair;

import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Tracker;
import com.itwillf.core.detect.TestSettings;
import com.itwillf.core.detect.Trading;
import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarRecorder;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * An exchange with BTC, ETH, WBTC and 60 ordinary coins, whose trades go through the real {@link
 * SecondBars} and {@link BarRecorder} into a {@link MarketWatch}, as in the scanner. Everything
 * runs on connection 0 until a test says otherwise.
 */
final class TestExchange {

    static final Instrument BTC = pair("BTC", "USDT");
    static final Instrument ETH = pair("ETH", "USDT");
    static final Instrument WBTC = pair("WBTC", "USDT");
    static final Instrument COIN = coin(7);
    /** Dollars in a usual second. */
    static final double VOLUME = 600;

    private static final CoinTable COINS = new CoinTable(Set.of("USDT"), Set.of(), Set.of(),
            Map.of("WBTC", new Tracker("BTC", 1)), Map.of());
    private static final int NETWORK_MS = 50;
    /** Shared, because it takes longest to make. */
    private static final List<BarChunk> DAY = day();

    /** What became of one event. The last phase is the one before it was over. */
    record Story(String coin, Direction direction, Level level, Phase lastPhase, EndReason end) {
    }

    private record Arrival(int connection, Trade trade, long receivedMs) {
    }

    /** What happens to the prices and volumes. */
    final Trading trading = listPairs(new Trading(2));
    private final Map<Instrument, Integer> connections = new HashMap<>();
    private final Map<Integer, Integer> delaysMs = new HashMap<>();
    private final Set<Integer> lost = new HashSet<>();
    private final List<Arrival> underway = new ArrayList<>();

    /** Every report, in order. */
    final List<TrackedEvent> reports = new ArrayList<>();
    /** What the store would have. */
    private final List<BarChunk> stored = new ArrayList<>(DAY);
    private long lastId;
    private int unknownSeconds;

    SecondBars bars;
    MarketWatch watch;

    private static Trading listPairs(Trading trading) {
        trading.add(BTC, 50_000, 100 * VOLUME).add(ETH, 3_000, 50 * VOLUME)
                .add(WBTC, 50_000, 5 * VOLUME);
        for (int i = 1; i <= 60; i++) {
            trading.add(coin(i), i, VOLUME);
        }
        return trading;
    }

    private static List<BarChunk> day() {
        Trading past = listPairs(new Trading(1));
        return past.history(past.pairs(), 24 * 60 + 15);
    }

    static Instrument coin(int number) {
        return pair("C" + number, "USDT");
    }

    // Before it opens

    TestExchange onConnection(int connection, Collection<Instrument> pairs) {
        pairs.forEach(pair -> connections.put(pair, connection));
        return this;
    }

    /** All of its trades arrive this much later than usual. */
    TestExchange delayed(int connection, int ms) {
        delaysMs.put(connection, ms);
        return this;
    }

    /** Warmed up, and with the longest window filled. */
    TestExchange open() {
        start();
        watch.ready(notNew());
        run(310);
        return this;
    }

    /** Connects a new scanner that knows the stored history. */
    private void start() {
        watch = new MarketWatch(Trading.EXCHANGE, TestSettings.DEFAULT, COINS,
                () -> new UUID(0, ++lastId), reports::add);
        BarRecorder recorder = new BarRecorder(Trading.EXCHANGE, chunk -> {
            stored.add(chunk);
            watch.history(chunk);
        });
        bars = new SecondBars(Trading.EXCHANGE, both(recorder, watch));
        byConnection().forEach((connection, pairs) ->
                bars.covered(connection, pairs, trading.nowMs()));
        List.copyOf(stored).forEach(watch::history);
    }

    private BarSink both(BarSink recorder, BarSink detection) {
        return new BarSink() {
            @Override
            public void closed(ClosedSecond second) {
                unknownSeconds += second.unknown().size();
                recorder.closed(second);
                detection.closed(second);
            }

            @Override
            public void unknown(Instrument pair, long startMs) {
                unknownSeconds++;
                recorder.unknown(pair, startMs);
                detection.unknown(pair, startMs);
            }
        };
    }

    private Map<Instrument, OptionalLong> notNew() {
        return trading.pairs().stream()
                .collect(Collectors.toMap(pair -> pair, pair -> OptionalLong.empty()));
    }

    private Map<Integer, Set<Instrument>> byConnection() {
        return trading.pairs().stream()
                .collect(Collectors.groupingBy(this::connectionOf, Collectors.toSet()));
    }

    private int connectionOf(Instrument pair) {
        return connections.getOrDefault(pair, 0);
    }

    // While it runs

    TestExchange run(int seconds) {
        for (int i = 0; i < seconds; i++) {
            trading.next().forEach(this::send);
            underway.sort(Comparator.comparingLong(Arrival::receivedMs));
            while (!underway.isEmpty() && underway.getFirst().receivedMs() < trading.nowMs()) {
                Arrival next = underway.removeFirst();
                bars.trade(next.connection(), next.trade(), next.receivedMs());
            }
            bars.advance(trading.nowMs());
        }
        return this;
    }

    private void send(Trade trade) {
        int connection = connectionOf(pair(trade.symbol().replace("USDT", ""), "USDT"));
        if (!lost.contains(connection)) {
            underway.add(new Arrival(connection, trade,
                    trade.timeMs() + NETWORK_MS + delaysMs.getOrDefault(connection, 0)));
        }
    }

    /** What was underway on it is lost. */
    void disconnect(int connection) {
        lost.add(connection);
        underway.removeIf(arrival -> arrival.connection() == connection);
        Set<String> symbols = byConnection().get(connection).stream()
                .map(Instrument::symbol).collect(Collectors.toSet());
        bars.gap(connection, new Gap(Trading.EXCHANGE, symbols, trading.nowMs(), Gap.OPEN));
    }

    void reconnect(int connection) {
        lost.remove(connection);
        bars.covered(connection, byConnection().get(connection), trading.nowMs());
    }

    /** A new pair, which trades from now on. */
    void list(Instrument pair, double price, double volume) {
        trading.add(pair, price, volume);
        bars.covered(connectionOf(pair), Set.of(pair), trading.nowMs());
        watch.ready(Map.of(pair, OptionalLong.of(trading.nowMs())));
    }

    /** A new scanner takes over from the stored bars and events. */
    void restartScanner() {
        underway.clear();
        start();
        Map<UUID, TrackedEvent> latest = new LinkedHashMap<>();
        reports.forEach(report -> latest.put(report.event().id(), report));
        watch.resume(List.copyOf(latest.values()));
        watch.ready(notNew());
    }

    // What came out

    /** Of every event, in the order in which they opened. */
    List<Story> stories() {
        Map<UUID, Story> stories = new LinkedHashMap<>();
        for (TrackedEvent report : reports) {
            Event event = report.event();
            Story before = stories.get(event.id());
            Phase phase = event.phase() == Phase.OVER && before != null
                    ? before.lastPhase() : event.phase();
            stories.put(event.id(), new Story(event.coin(), event.direction(), event.level(), phase,
                    event.endReason()));
        }
        return List.copyOf(stories.values());
    }

    /** The last report of the only event. */
    Event onlyEvent() {
        if (stories().size() != 1) {
            throw new AssertionError("not one event: " + stories());
        }
        return reports.getLast().event();
    }

    /** Seconds of single pairs that were not known, or turned out to be incomplete. */
    int unknownSeconds() {
        return unknownSeconds;
    }
}

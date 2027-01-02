package com.itwillf.core;

import static com.itwillf.core.detect.Trading.pair;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Binance with BTC, ETH, WBTC and 60 ordinary coins, whose trades go through the real {@link
 * SecondBars} and {@link BarRecorder} into a {@link MarketWatch}, as in the scanner. If a test asks
 * for it, also Bybit with BTC, ETH and the first 20 of the coins. Everything of Binance runs on
 * connection 0 and everything of Bybit on 10 until a test says otherwise.
 */
final class TestExchange {

    static final Instrument BTC = pair("BTC", "USDT");
    static final Instrument ETH = pair("ETH", "USDT");
    static final Instrument WBTC = pair("WBTC", "USDT");
    static final Instrument COIN = coin(7);
    static final String BINANCE = Trading.EXCHANGE;
    static final String BYBIT = "bybit";
    /** Bybit's connections have numbers from this on. */
    static final int ON_BYBIT = 10;
    /** Dollars in a usual second. */
    static final double VOLUME = 600;

    private static final CoinTable COINS = new CoinTable(Set.of("USDT"), Set.of(),
            Set.of("S1", "S2", "S3", "S4", "S5", "SX"),
            Map.of("WBTC", new Tracker("BTC", 1)), Map.of());
    private static final int NETWORK_MS = 50;
    /** Shared, because it takes longest to make. */
    private static final List<BarChunk> DAY = day(listPairs(new Trading(1)));
    private static final List<BarChunk> BYBIT_DAY = day(listBybitPairs(new Trading(3)));

    /** What became of one event. The last phase is the one before it was over. */
    record Story(String coin, Direction direction, Level level, Phase lastPhase, EndReason end) {
    }

    private record Arrival(int connection, Trade trade, long receivedMs) {
    }

    /** What happens to the prices and volumes. */
    final Trading trading = listPairs(new Trading(2));
    /** The same for Bybit, with trades of its own. No pairs if a test does not ask for it. */
    final Trading bybit = new Trading(4);
    private final Map<Instrument, Integer> connections = new HashMap<>();
    private final Map<Integer, Integer> delaysMs = new HashMap<>();
    private final Set<Integer> lost = new HashSet<>();
    private final List<Arrival> underway = new ArrayList<>();

    /** Every report, in order. */
    final List<TrackedEvent> reports = new ArrayList<>();
    /** What was joined, before the start or by its prices. */
    final List<CoinLink> links = new ArrayList<>();
    /** What the store would have. */
    private final List<BarChunk> stored = new ArrayList<>(DAY);
    private long lastId;
    private int unknownSeconds;
    /** Exchanges that are warmed up later, or never. */
    private final Set<String> unready = new HashSet<>();
    /** The same for single pairs. */
    private final Set<Instrument> unreadyPairs = new HashSet<>();

    private int withoutConnection = -1;

    /** Those of Binance. */
    SecondBars bars;
    private SecondBars bybitBars;
    MarketWatch watch;

    private static Trading listPairs(Trading trading) {
        trading.add(BTC, 50_000, 100 * VOLUME).add(ETH, 3_000, 50 * VOLUME)
                .add(WBTC, 50_000, 5 * VOLUME);
        for (int i = 1; i <= 60; i++) {
            trading.add(coin(i), i, VOLUME);
        }
        return trading;
    }

    private static Trading listBybitPairs(Trading trading) {
        trading.add(onBybit(BTC), 50_000, 100 * VOLUME / 2).add(onBybit(ETH), 3_000, 50 * VOLUME / 2);
        for (int i = 1; i <= 20; i++) {
            trading.add(onBybit(coin(i)), i, VOLUME / 2);
        }
        return trading;
    }

    private static List<BarChunk> day(Trading past) {
        return past.history(past.pairs(), 24 * 60 + 15);
    }

    static Instrument coin(int number) {
        return pair("C" + number, "USDT");
    }

    static Instrument onBybit(Instrument pair) {
        return pair(BYBIT, pair.base(), pair.quote());
    }

    // Before it opens

    TestExchange withBybit() {
        listBybitPairs(bybit);
        stored.addAll(BYBIT_DAY);
        return this;
    }

    /** These coins of Binance are known to be the same on Bybit. */
    TestExchange joined(Collection<Instrument> pairs) {
        pairs.forEach(pair -> links.add(new CoinLink(pair.base(), BINANCE, BYBIT,
                Instant.ofEpochMilli(trading.nowMs()), 1, 1)));
        return this;
    }

    /** Its trades arrive, but it is not warmed up when the other one starts. */
    TestExchange unready(String exchange) {
        unready.add(exchange);
        return this;
    }

    /** Its exchange is warmed up without it. */
    TestExchange unready(Instrument pair) {
        unreadyPairs.add(pair);
        return this;
    }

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
        watch.resume(List.of(), List.copyOf(links));
        watch.ready(notNew());
        run(310);
        return this;
    }

    /** Connects a new scanner that knows the stored history. */
    private void start() {
        SequencedMap<String, CoinTable> coins = new LinkedHashMap<>();
        coins.put(BINANCE, COINS);
        if (!bybit.pairs().isEmpty()) {
            coins.put(BYBIT, COINS);
        }
        watch = new MarketWatch(coins, new CoinRules(Set.of(), Set.of()), TestSettings.DEFAULT,
                () -> new UUID(0, ++lastId), reports::add, links::add, detection -> { });
        bars = bars(BINANCE);
        bybitBars = coins.containsKey(BYBIT) ? bars(BYBIT) : null;
        byConnection().forEach((connection, pairs) -> {
            if (connection != withoutConnection) {
                barsOf(connection).covered(connection, pairs, trading.nowMs());
            }
        });
        List.copyOf(stored).stream().filter(chunk -> !unready.contains(chunk.exchange()))
                .forEach(watch::history);
    }

    private SecondBars bars(String exchange) {
        BarRecorder recorder = new BarRecorder(exchange, chunk -> {
            stored.add(chunk);
            watch.history(chunk);
        });
        return new SecondBars(exchange, both(recorder, watch.sink(exchange)));
    }

    private SecondBars barsOf(int connection) {
        return connection < ON_BYBIT ? bars : bybitBars;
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
        return pairs().filter(pair -> !unready.contains(pair.exchange())
                        && !unreadyPairs.contains(pair))
                .collect(Collectors.toMap(pair -> pair, pair -> OptionalLong.empty()));
    }

    /** Of both exchanges. */
    private Stream<Instrument> pairs() {
        return Stream.concat(trading.pairs().stream(), bybit.pairs().stream());
    }

    private Map<Integer, Set<Instrument>> byConnection() {
        return pairs().collect(Collectors.groupingBy(this::connectionOf, Collectors.toSet()));
    }

    private int connectionOf(Instrument pair) {
        return connections.getOrDefault(pair, pair.exchange().equals(BYBIT) ? ON_BYBIT : 0);
    }

    // While it runs

    TestExchange run(int seconds) {
        for (int i = 0; i < seconds; i++) {
            trading.next().forEach(this::send);
            bybit.next().forEach(this::send);
            underway.sort(Comparator.comparingLong(Arrival::receivedMs));
            while (!underway.isEmpty() && underway.getFirst().receivedMs() < trading.nowMs()) {
                Arrival next = underway.removeFirst();
                barsOf(next.connection()).trade(next.connection(), next.trade(), next.receivedMs());
            }
            bars.advance(trading.nowMs());
            if (bybitBars != null) {
                bybitBars.advance(trading.nowMs());
            }
        }
        return this;
    }

    private void send(Trade trade) {
        int connection = connectionOf(
                pair(trade.exchange(), trade.symbol().replace("USDT", ""), "USDT"));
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
        String exchange = connection < ON_BYBIT ? BINANCE : BYBIT;
        barsOf(connection).gap(connection,
                new Gap(exchange, symbols, trading.nowMs(), Gap.OPEN));
    }

    void reconnect(int connection) {
        lost.remove(connection);
        barsOf(connection).covered(connection, byConnection().get(connection), trading.nowMs());
    }

    /** A new pair, which trades from now on. */
    void list(Instrument pair, double price, double volume) {
        (pair.exchange().equals(BYBIT) ? bybit : trading).add(pair, price, volume);
        int connection = connectionOf(pair);
        barsOf(connection).covered(connection, Set.of(pair), trading.nowMs());
        watch.ready(Map.of(pair, OptionalLong.of(trading.nowMs())));
    }

    /** The exchange that was not is warmed up now, while the other one goes on. */
    void warmUp(String exchange) {
        unready.remove(exchange);
        List.copyOf(stored).stream().filter(chunk -> chunk.exchange().equals(exchange))
                .forEach(watch::history);
        watch.ready(pairs().filter(pair -> pair.exchange().equals(exchange))
                .collect(Collectors.toMap(pair -> pair, pair -> OptionalLong.empty())));
    }

    /** A new scanner takes over from the stored bars and events. */
    void restartScanner() {
        restartScanner(0);
    }

    /** The new scanner cannot reach the exchange of this connection. */
    void restartWithout(int connection) {
        withoutConnection = connection;
        restartScanner();
    }

    /** @param seconds how long it collects before it is warmed up and goes on with the events */
    void restartScanner(int seconds) {
        underway.clear();
        start();
        run(seconds);
        Map<UUID, TrackedEvent> latest = new LinkedHashMap<>();
        reports.forEach(report -> latest.put(report.event().id(), report));
        watch.resume(List.copyOf(latest.values()), List.copyOf(links));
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

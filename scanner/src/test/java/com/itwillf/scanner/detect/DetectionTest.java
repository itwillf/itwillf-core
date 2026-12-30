package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.FakeBybit;
import com.itwillf.adapters.testing.LocalServer;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.Venue;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.scanner.ScannerApplication;
import com.itwillf.store.Database;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The whole app in real time, with 12 pairs that traded quietly for days and trade on. Bybit has the
 * same coins, at the same prices, and one of its own.
 */
@ExtendWith(OutputCaptureExtension.class)
class DetectionTest {

    private static final Instrument[] PAIRS = IntStream.range(0, 12)
            .mapToObj(i -> i == 0 ? "BTC" : i == 1 ? "ETH" : "C" + i)
            .map(base -> new Instrument("binance", base + "USDT", base, "USDT"))
            .toArray(Instrument[]::new);
    private static final Instrument[] BYBIT_PAIRS = Stream.concat(Arrays.stream(PAIRS).map(Instrument::base),
                    Stream.of("OWN"))
            .map(base -> new Instrument("bybit", base + "USDT", base, "USDT"))
            .toArray(Instrument[]::new);
    private static final String PUMPED = "C5USDT";
    private static final double PRICE = 100;

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 1);
    private final EventStore store = new EventStore(pool);
    private final FakeBinance binance = new FakeBinance();
    private final FakeBybit bybit = new FakeBybit();
    private final Map<Instrument, Double> prices = new ConcurrentHashMap<>();
    /** The last id of each pair. A missing one means that a trade was lost on Binance. */
    private final Map<Instrument, Long> ids = new ConcurrentHashMap<>();
    private final ScheduledExecutorService market = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean trading = true;

    @BeforeEach
    void openExchanges() {
        open(binance, PAIRS);
        open(bybit, BYBIT_PAIRS);
        market.scheduleAtFixedRate(() -> {
            if (trading) {
                prices.forEach((pair, price) -> trade(pair, price, 100));
            }
        }, 0, 500, TimeUnit.MILLISECONDS);
    }

    private void open(LocalServer exchange, Instrument... pairs) {
        exchange.list(pairs);
        // $6,000 a minute, and a price that goes up and down by 0.02%.
        exchange.past(System.currentTimeMillis() - Duration.ofDays(3).toMillis(), (symbol, startMs) -> {
            double price = PRICE * (1 + (startMs / 60_000 + symbol.hashCode()) % 3 * 0.0002);
            return new Bar(price, price, price, price, 3_000, 3_000, 60);
        });
        for (Instrument pair : pairs) {
            prices.put(pair, PRICE);
        }
    }

    @AfterEach
    void closeExchanges() {
        market.shutdownNow();
        binance.close();
        bybit.close();
        pool.close();
    }

    @Test
    void aPumpBecomesAnEventThatGoesOnAfterARestart() {
        Event before;
        int requests;
        try (var app = start()) {
            long pumpedAt = pump(1.05);
            before = awaitEvent(event -> true);
            long tookMs = System.currentTimeMillis() - pumpedAt;
            assertTrue(tookMs < 5_000, "after " + tookMs + " ms");
            assertEquals("C5", before.coin());
            assertEquals(Direction.UP, before.direction());
            assertEquals(5, before.priceChangePct(), 0.1);
            assertNull(before.listedAt());
            assertEquals(List.of("binance"), before.venues().stream().map(venue -> venue.exchange()).toList());
            requests = binance.candleRequests();
            assertEquals(2 * PAIRS.length, requests);
        }

        Instant restartedAt = Instant.now();
        try (var app = run()) {
            // The event goes on at once, before any window is whole again.
            awaitHeartbeat(restartedAt);
            pump(1.12);
            Event after = awaitEvent(event -> event.priceChangePct() > 11);
            assertEquals(before.id(), after.id());
            assertEquals(before.startedAt(), after.startedAt());
            assertEquals(12, after.priceChangePct(), 0.1);
            assertEquals(Phase.BUILDING, after.phase());
            assertEquals(requests, binance.candleRequests(), "the first scanner stored them");
        }
        assertEquals(1, store.latest(50).size());
    }

    /** The move may long be over, and nobody knows what happened to it. */
    @Test
    void anEventFromBeforeALongOutageEndsAndANewMoveIsANewEvent() throws SQLException {
        Event before;
        try (var app = start()) {
            pump(1.05);
            before = awaitEvent(event -> true);
        }
        twoHoursPass();

        try (var app = start()) {
            pump(1.12);
            Event after = awaitEvent(event -> event.phase() != Phase.OVER);
            assertNotEquals(before.id(), after.id());
            assertEquals("C5", after.coin());
            // From the price it had when the scanner came back.
            assertEquals(100 * (1.12 / 1.05 - 1), after.priceChangePct(), 0.1);
        }
        Event old = events().stream().filter(event -> event.id().equals(before.id())).findFirst().orElseThrow();
        assertEquals(EndReason.DATA_LOST, old.endReason());
        assertEquals(2, events().size());
    }

    /** What was published last is that much older. */
    private void twoHoursPass() throws SQLException {
        String older = "to_jsonb((body ->> '%s')::timestamptz - interval '2 hours')";
        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute("set time zone 'UTC'");
            statement.execute("update scanner_status set body = jsonb_set(body, '{heartbeatAt}', "
                    + older.formatted("heartbeatAt") + ")");
            for (String time : List.of("startedAt", "detectedAt", "updatedAt")) {
                statement.execute("update event set body = jsonb_set(body, '{" + time + "}', "
                        + older.formatted(time) + ")");
            }
            statement.execute("update event set started_at = started_at - interval '2 hours',"
                    + " updated_at = updated_at - interval '2 hours'");
        }
    }

    @Test
    void aDroppedConnectionMakesNoEvent() {
        try (var app = start()) {
            binance.refuseConnections(true);
            int attempts = binance.attempts().size();
            binance.cutConnections();
            // Meanwhile a coin moves, and nobody sees the way there.
            FakeBinance.await("another attempt", () -> binance.attempts().size() > attempts);
            prices.put(pumped("binance"), PRICE * 1.3);
            binance.refuseConnections(false);
            binance.awaitConnections(2);
            binance.awaitSubscribed(PUMPED);
            burst(pumped("binance"), PRICE * 1.3);
            // The shortest window is whole again after 10 s, and only then could it be wrong.
            awaitSeconds(app, 13);
        }
        assertEquals(List.of(), store.latest(50));
    }

    @Test
    void aJoinedCoinThatPumpsOnBothIsOneEvent() {
        joined("C5");
        try (var app = startBoth()) {
            pump(pumped("bybit"), 1.05);
            pump(pumped("binance"), 1.05);
            Event event = awaitEvent(each -> each.venues().size() == 2);
            assertEquals("C5", event.coin());
            assertEquals(List.of("binance", "bybit"),
                    event.venues().stream().map(Venue::exchange).sorted().toList());
            assertEquals(5, event.priceChangePct(), 0.1);
            awaitSeconds(app, 3);
        }
        assertEquals(1, events().size());
    }

    /** It answers with a 403, or gives its pairs away but no trades. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void binanceGoesOnWithoutBybit(boolean forbidden) {
        bybit.refuseConnections(true);
        if (forbidden) {
            bybit.failNextList(403, null);
        }
        Instant startedAt = Instant.now();
        try (var app = run("binance,bybit", "--itwillf.start-patience=3s")) {
            awaitHeartbeat(startedAt, PAIRS.length, true, false);
            awaitSeconds(app, 11);
            long pumpedAt = pump(1.05);
            Event event = awaitEvent(each -> true);
            long tookMs = System.currentTimeMillis() - pumpedAt;
            assertTrue(tookMs < 5_000, "after " + tookMs + " ms");
            assertEquals("C5", event.coin());
            assertEquals(5, event.priceChangePct(), 0.1);
            assertEquals(List.of("binance"), event.venues().stream().map(Venue::exchange).toList());
        }
        assertEquals(1, events().size());
    }

    @Test
    void bybitJoinsInWhenItIsBack() {
        bybit.refuseConnections(true);
        Instant startedAt = Instant.now();
        try (var app = run("binance,bybit", "--itwillf.start-patience=1s")) {
            awaitHeartbeat(startedAt, PAIRS.length, true, false);
            bybit.refuseConnections(false);
            awaitHeartbeat(startedAt, PAIRS.length + BYBIT_PAIRS.length, true, true);
        }
        assertEquals(List.of(), events());
    }

    @Test
    void anEventLedByBybitGoesOnAfterARestart() {
        Instrument own = BYBIT_PAIRS[BYBIT_PAIRS.length - 1];
        Event before;
        try (var app = startBoth()) {
            pump(own, 1.05);
            before = awaitEvent(event -> true);
            assertEquals("OWN", before.coin());
            assertEquals(List.of("bybit"), before.venues().stream().map(Venue::exchange).toList());
        }

        Instant restartedAt = Instant.now();
        try (var app = run("binance,bybit")) {
            awaitHeartbeat(restartedAt, PAIRS.length + BYBIT_PAIRS.length, true, true);
            pump(own, 1.12);
            Event after = awaitEvent(event -> event.priceChangePct() > 11);
            assertEquals(before.id(), after.id());
            assertEquals(before.startedAt(), after.startedAt());
            assertEquals(12, after.priceChangePct(), 0.1);
        }
        assertEquals(1, events().size());
    }

    /** That takes 10 minutes of close prices, so it is stored from before. */
    private void joined(String ticker) {
        store.claim().link(new CoinLink(ticker, "binance", "bybit", Instant.now(), PRICE, PRICE));
    }

    /** Requests for candles hang, as they may while Binance limits them. */
    @Test
    void closesWellInTimeDuringTheWarmUp() {
        binance.holdCandles();
        var app = run();
        binance.awaitCandleRequest();
        long startedAt = System.nanoTime();
        app.close();

        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(tookMs < 10_000, tookMs + " ms");
        assertEquals(Optional.empty(), store.statusJson());
    }

    @Test
    void collectsWhileTheDatabaseIsDownAndWarmsUpOnceItIsBack(CapturedOutput output) {
        TestDatabase.cutOff(url);
        try (var app = run()) {
            binance.awaitSubscribed(PUMPED);
            FakeBinance.await("outage", () -> output.getAll().contains("Cannot read price history"));
            TestDatabase.restore(url);
            awaitHeartbeat(Instant.EPOCH);
        }
    }

    /** Once it is warm and has seen the shortest window. */
    private ConfigurableApplicationContext start() {
        Instant startedAt = Instant.now();
        var app = run();
        awaitHeartbeat(startedAt);
        awaitSeconds(app, 11);
        return app;
    }

    private ConfigurableApplicationContext startBoth() {
        Instant startedAt = Instant.now();
        var app = run("binance,bybit");
        awaitHeartbeat(startedAt, PAIRS.length + BYBIT_PAIRS.length, true, true);
        awaitSeconds(app, 11);
        return app;
    }

    /** Waits until the detection has evaluated this many more seconds. */
    private static void awaitSeconds(ConfigurableApplicationContext app, int count) {
        LiveWatch watch = app.getBean(LiveWatch.class);
        long fromMs = lastSecondMs(watch);
        FakeBinance.await(count + " seconds", () -> lastSecondMs(watch) >= fromMs + count * 1_000L);
    }

    private static long lastSecondMs(LiveWatch watch) {
        return watch.state().byExchange().get("binance").lastSecondMs();
    }

    private ConfigurableApplicationContext run() {
        return run("binance");
    }

    private ConfigurableApplicationContext run(String exchanges, String... more) {
        String[] usual = {"--server.port=0",
                "--itwillf.database-url=" + url,
                "--itwillf.exchanges=" + exchanges,
                "--itwillf.binance.rest-url=http://localhost:" + binance.port(),
                "--itwillf.binance.stream-url=ws://localhost:" + binance.port(),
                "--itwillf.bybit.rest-url=http://localhost:" + bybit.port(),
                "--itwillf.bybit.stream-url=ws://localhost:" + bybit.port()};
        return new SpringApplicationBuilder(ScannerApplication.class).run(
                Stream.concat(Arrays.stream(usual), Arrays.stream(more)).toArray(String[]::new));
    }

    private void awaitHeartbeat(Instant after) {
        awaitHeartbeat(after, PAIRS.length, true);
    }

    /** @param up for each exchange */
    private void awaitHeartbeat(Instant after, int pairs, Boolean... up) {
        FakeBinance.await("heartbeat", () -> store.statusJson()
                .map(json -> EventJson.mapper().readValue(json, ScannerStatus.class))
                .filter(status -> status.heartbeatAt().isAfter(after))
                .filter(status -> status.pairCount() == pairs
                        && status.exchanges().stream().map(ExchangeStatus::up).toList().equals(List.of(up)))
                .isPresent());
    }

    /** All conditions are met at once. Returns when. */
    private long pump(double multiple) {
        return pump(pumped("binance"), multiple);
    }

    private static Instrument pumped(String exchange) {
        return new Instrument(exchange, PUMPED, "C5", "USDT");
    }

    private long pump(Instrument pair, double multiple) {
        prices.put(pair, PRICE * multiple);
        long now = System.currentTimeMillis();
        burst(pair, PRICE * multiple);
        return now;
    }

    private void burst(Instrument pair, double price) {
        for (int i = 0; i < 15; i++) {
            trade(pair, price, 5_000);
        }
    }

    private synchronized void trade(Instrument pair, double price, double dollars) {
        LocalServer exchange = pair.exchange().equals("binance") ? binance : bybit;
        exchange.trade(pair.symbol(), price, dollars / price, Side.BUY, ids.merge(pair, 1L, Long::sum));
    }

    private Event awaitEvent(Predicate<Event> condition) {
        FakeBinance.await("event", () -> events().stream().anyMatch(condition));
        return events().stream().filter(condition).findFirst().orElseThrow();
    }

    private List<Event> events() {
        return store.latest(50).stream().map(stored -> EventJson.readEvent(stored.json())).toList();
    }
}

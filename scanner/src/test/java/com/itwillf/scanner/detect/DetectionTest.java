package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Phase;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/** The whole app in real time, with 12 pairs that traded quietly for days and trade on. */
@ExtendWith(OutputCaptureExtension.class)
class DetectionTest {

    private static final Instrument[] PAIRS = IntStream.range(0, 12)
            .mapToObj(i -> i == 0 ? "BTC" : i == 1 ? "ETH" : "C" + i)
            .map(base -> new Instrument("binance", base + "USDT", base, "USDT"))
            .toArray(Instrument[]::new);
    private static final String PUMPED = "C5USDT";
    private static final double PRICE = 100;

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 1);
    private final EventStore store = new EventStore(pool);
    private final FakeBinance binance = new FakeBinance();
    private final Map<String, Double> prices = new ConcurrentHashMap<>();
    /** The last id of each pair. A missing one means that a trade was lost. */
    private final Map<String, Long> ids = new ConcurrentHashMap<>();
    private final ScheduledExecutorService market = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean trading = true;

    @BeforeEach
    void openExchange() {
        binance.list(PAIRS);
        // $6,000 a minute, and a price that goes up and down by 0.02%.
        binance.past(System.currentTimeMillis() - Duration.ofDays(3).toMillis(), (symbol, startMs) -> {
            double price = PRICE * (1 + (startMs / 60_000 + symbol.hashCode()) % 3 * 0.0002);
            return new Bar(price, price, price, price, 3_000, 3_000, 60);
        });
        for (Instrument pair : PAIRS) {
            prices.put(pair.symbol(), PRICE);
        }
        market.scheduleAtFixedRate(() -> {
            if (trading) {
                prices.forEach((symbol, price) -> trade(symbol, price, 100));
            }
        }, 0, 500, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    void closeExchange() {
        market.shutdownNow();
        binance.close();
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
            prices.put(PUMPED, PRICE * 1.3);
            binance.refuseConnections(false);
            binance.awaitConnections(2);
            binance.awaitSubscribed(PUMPED);
            burst(PUMPED, PRICE * 1.3);
            // The shortest window is whole again after 10 s, and only then could it be wrong.
            awaitSeconds(app, 13);
        }
        assertEquals(List.of(), store.latest(50));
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

    /** Waits until the detection has evaluated this many more seconds. */
    private static void awaitSeconds(ConfigurableApplicationContext app, int count) {
        LiveWatch watch = app.getBean(LiveWatch.class);
        long fromMs = watch.state().lastSecondMs();
        FakeBinance.await(count + " seconds", () -> watch.state().lastSecondMs() >= fromMs + count * 1_000L);
    }

    private ConfigurableApplicationContext run() {
        return new SpringApplicationBuilder(ScannerApplication.class).run("--server.port=0",
                "--itwillf.database-url=" + url,
                "--itwillf.binance.rest-url=http://localhost:" + binance.port(),
                "--itwillf.binance.stream-url=ws://localhost:" + binance.port());
    }

    private void awaitHeartbeat(Instant after) {
        FakeBinance.await("heartbeat", () -> store.statusJson()
                .map(json -> EventJson.mapper().readValue(json, ScannerStatus.class))
                .filter(status -> status.heartbeatAt().isAfter(after))
                .filter(status -> status.pairCount() == PAIRS.length && status.exchanges().getFirst().up())
                .isPresent());
    }

    /** All conditions are met at once. Returns when. */
    private long pump(double multiple) {
        prices.put(PUMPED, PRICE * multiple);
        long now = System.currentTimeMillis();
        burst(PUMPED, PRICE * multiple);
        return now;
    }

    private void burst(String symbol, double price) {
        for (int i = 0; i < 15; i++) {
            trade(symbol, price, 5_000);
        }
    }

    private synchronized void trade(String symbol, double price, double dollars) {
        binance.trade(symbol, price, dollars / price, Side.BUY, ids.merge(symbol, 1L, Long::sum));
    }

    private Event awaitEvent(Predicate<Event> condition) {
        FakeBinance.await("event", () -> events().stream().anyMatch(condition));
        return events().stream().filter(condition).findFirst().orElseThrow();
    }

    private List<Event> events() {
        return store.latest(50).stream().map(stored -> EventJson.readEvent(stored.json())).toList();
    }
}

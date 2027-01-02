package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.FakeBybit;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.scanner.ScannerApplication;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

/** The whole app in real time. A bar is known only if all of its 10 seconds were covered. */
@ExtendWith(OutputCaptureExtension.class)
class CollectorTest {

    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Instrument ETH = new Instrument("binance", "ETHUSDT", "ETH", "USDT");
    private static final Instrument BYBIT_BTC = new Instrument("bybit", "BTCUSDT", "BTC", "USDT");
    private static final int BAR_MS = 10_000;

    private final String url = TestDatabase.freshUrl();
    private FakeBinance binance;
    private FakeBybit bybit;
    private long trades;

    @BeforeEach
    void startExchanges() {
        binance = new FakeBinance();
        binance.list(BTC, ETH);
        bybit = new FakeBybit();
        bybit.list(BYBIT_BTC);
    }

    @AfterEach
    void stopExchanges() {
        binance.close();
        bybit.close();
    }

    @Test
    void tradesEndUpInTheDatabase(CapturedOutput output) throws InterruptedException {
        long barMs;
        try (var app = start("binance,bybit")) {
            bybit.awaitSubscribed("BTCUSDT");
            barMs = tradeInTheNextBar();
        }

        Bar bar = bar(barMs, BTC);
        assertEquals(3, bar.trades());
        assertEquals(100, bar.open());
        assertEquals(102, bar.close());
        assertEquals(Bar.NONE, bar(barMs, ETH));
        assertEquals(1, bar(barMs, BYBIT_BTC).trades());
        assertEquals(50, bar(barMs, BYBIT_BTC).close());
        assertTrue(output.getAll().contains("Collecting"));
        // Not even in part.
        String password = url.substring(url.indexOf(':', 13) + 1, url.indexOf('@'));
        assertTrue(!output.getAll().contains(url) && !output.getAll().contains(":" + password + "@"));
    }

    @Test
    void aRestartFillsTheRestOfTheMinute() throws InterruptedException {
        // Both bars must be in one minute, with one in between for the restart.
        long intoMinuteMs = System.currentTimeMillis() % 60_000;
        if (intoMinuteMs > 10_000) {
            Thread.sleep(60_000 - intoMinuteMs);
        }
        long firstMs;
        long secondMs;
        try (var app = start("binance")) {
            firstMs = tradeInTheNextBar();
        }
        try (var app = start("binance")) {
            secondMs = tradeInTheNextBar();
        }

        assertEquals(firstMs / 60_000, secondMs / 60_000, "the machine was too slow for one minute");
        assertEquals(1, stored("binance", firstMs).size());
        assertEquals(3, bar(firstMs, BTC).trades());
        assertEquals(3, bar(secondMs, BTC).trades());
    }

    /** With an event from before that only Bybit could go on with, and one that Binance can. */
    @Test
    void onlyBinance() {
        Instant minuteAgo = Instant.now().minusSeconds(60);
        UUID lost = new UUID(0, 1);
        UUID kept = new UUID(0, 2);
        try (var pool = Database.open(url, 1)) {
            var store = new EventStore(pool);
            var before = store.claim();
            before.heartbeat(new ScannerStatus(minuteAgo, 2, List.of()));
            before.publishTracked(List.of(
                    open(lost, EventSamples.only("bybit", building(lost, "XYZ", minuteAgo))),
                    open(kept, EventSamples.only("binance", building(kept, "BTC", minuteAgo)))));

            try (var app = start("binance")) {
                FakeBinance.await("the end of Bybit's event",
                        () -> event(store, lost).endReason() == EndReason.DATA_LOST);
                assertEquals(Phase.BUILDING, event(store, kept).phase());
                FakeBinance.await("a heartbeat", () -> EventJson.mapper()
                        .readValue(store.statusJson().orElseThrow(), ScannerStatus.class).exchanges().stream()
                        .map(ExchangeStatus::exchange).toList().equals(List.of("binance")));
            }
        }
        assertEquals(0, bybit.attempts().size() + bybit.listRequests().size() + bybit.candleRequests());
    }

    private static Event building(UUID id, String coin, Instant at) {
        return EventSamples.pump(id, coin, Level.MOVE, Phase.BUILDING, at, at);
    }

    private static TrackedEvent open(UUID id, Event event) {
        String pair = Listing.key(event.venues().getFirst().exchange(), event.coin() + "USDT");
        long at = event.startedAt().toEpochMilli();
        return new TrackedEvent(event, new EventMemory(pair, Map.of(pair, 1.0), 1.2, at, at, at,
                EventMemory.NOT_INTERRUPTED, Map.of(), 1, 2, EventMemory.NOT_PAST_START, null, null, false,
                null, null));
    }

    private static Event event(EventStore store, UUID id) {
        return store.latest(50).stream().filter(event -> event.id().equals(id))
                .map(event -> EventJson.readEvent(event.json())).findFirst().orElseThrow();
    }

    private ConfigurableApplicationContext start(String exchanges) {
        var app = new SpringApplicationBuilder(ScannerApplication.class).run("--server.port=0",
                "--itwillf.database-url=" + url,
                "--itwillf.exchanges=" + exchanges,
                "--itwillf.binance.rest-url=http://localhost:" + binance.port(),
                "--itwillf.binance.stream-url=ws://localhost:" + binance.port(),
                "--itwillf.bybit.rest-url=http://localhost:" + bybit.port(),
                "--itwillf.bybit.stream-url=ws://localhost:" + bybit.port());
        binance.awaitSubscribed("BTCUSDT");
        return app;
    }

    /** Returns the start of the bar, once it is over and its last second has closed. */
    private long tradeInTheNextBar() throws InterruptedException {
        long barMs = (System.currentTimeMillis() / BAR_MS + 1) * BAR_MS;
        Thread.sleep(barMs + 2_000 - System.currentTimeMillis());
        for (int i = 0; i < 3; i++) {
            binance.trade("BTCUSDT", 100 + i, 1, Side.BUY, ++trades);
        }
        bybit.trade("BTCUSDT", 50, 1, Side.SELL, 1); // Nobody hears it if Bybit is off.
        Thread.sleep(barMs + BAR_MS + 900 - System.currentTimeMillis());
        bybit.trade("BTCUSDT", 50, 1, Side.SELL, 2); // Unlike Binance it sends no pings, which also end a second.
        Thread.sleep(barMs + BAR_MS + 1_500 - System.currentTimeMillis());
        return barMs;
    }

    private Bar bar(long barMs, Instrument pair) {
        return stored(pair.exchange(), barMs).getFirst().bar(pair, (int) (barMs % 60_000 / BAR_MS));
    }

    private List<BarChunk> stored(String exchange, long ms) {
        Instant minute = Instant.ofEpochMilli(ms - ms % 60_000);
        try (var pool = Database.open(url, 1)) {
            return new BarStore(pool).read(exchange, 10, minute, minute.plusSeconds(60));
        }
    }
}

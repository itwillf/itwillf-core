package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.scanner.ScannerApplication;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.testing.TestDatabase;
import java.time.Instant;
import java.util.List;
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
    private static final int BAR_MS = 10_000;

    private final String url = TestDatabase.freshUrl();
    private FakeBinance binance;
    private long trades;

    @BeforeEach
    void startExchange() {
        binance = new FakeBinance();
        binance.list(BTC, ETH);
    }

    @AfterEach
    void stopExchange() {
        binance.close();
    }

    @Test
    void tradesEndUpInTheDatabase(CapturedOutput output) throws InterruptedException {
        long barMs;
        try (var app = start()) {
            barMs = tradeInTheNextBar();
        }

        Bar bar = bar(barMs, BTC);
        assertEquals(3, bar.trades());
        assertEquals(100, bar.open());
        assertEquals(102, bar.close());
        assertEquals(Bar.NONE, bar(barMs, ETH));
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
        try (var app = start()) {
            firstMs = tradeInTheNextBar();
        }
        try (var app = start()) {
            secondMs = tradeInTheNextBar();
        }

        assertEquals(firstMs / 60_000, secondMs / 60_000, "the machine was too slow for one minute");
        assertEquals(1, stored(firstMs).size());
        assertEquals(3, bar(firstMs, BTC).trades());
        assertEquals(3, bar(secondMs, BTC).trades());
    }

    private ConfigurableApplicationContext start() {
        var app = new SpringApplicationBuilder(ScannerApplication.class).run("--server.port=0",
                "--itwillf.database-url=" + url,
                "--itwillf.binance.rest-url=http://localhost:" + binance.port(),
                "--itwillf.binance.stream-url=ws://localhost:" + binance.port());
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
        Thread.sleep(barMs + BAR_MS + 1_500 - System.currentTimeMillis());
        return barMs;
    }

    private Bar bar(long barMs, Instrument pair) {
        return stored(barMs).getFirst().bar(pair, (int) (barMs % 60_000 / BAR_MS));
    }

    private List<BarChunk> stored(long ms) {
        Instant minute = Instant.ofEpochMilli(ms - ms % 60_000);
        try (var pool = Database.open(url, 1)) {
            return new BarStore(pool).read("binance", 10, minute, minute.plusSeconds(60));
        }
    }
}

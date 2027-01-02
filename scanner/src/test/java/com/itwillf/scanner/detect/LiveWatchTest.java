package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class LiveWatchTest {

    private static final long NOW = Instant.parse("2026-12-28T10:00:00Z").toEpochMilli();

    private final LiveWatch watch = new LiveWatch(new MarketWatch(
            new TreeMap<>(CoinsFile.read(Set.of("binance", "bybit")).byExchange()),
            new CoinRules(Set.of(), Set.of()),
            new DetectionSettings(List.of(new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1)), 250_000, 25_000, 10, 5,
                    0.6, 1, 2, 6, 12, 0.5, 0.25, new BusyPeriods(3, 60, 0.15, 2)),
            UUID::randomUUID, event -> { }, link -> { }, detection -> { }));

    @Test
    void looksAtTheWatchOnceASecondInAll() {
        second("binance", NOW, "BTC");
        LiveWatch.State first = watch.state();
        assertEquals(List.of("binance", "bybit"), List.copyOf(first.byExchange().keySet()));

        second("bybit", NOW, "BTC");
        assertEquals(first, watch.state());

        second("bybit", NOW + 1_000, "BTC");
        assertEquals(NOW + 1_000, watch.state().byExchange().get("binance").lastSecondMs());
        assertEquals(NOW + 2_000, watch.state().byExchange().get("bybit").lastSecondMs());
    }

    /** They are compared once a minute. */
    @Test
    void logsTickersThatSeveralCoinsShareWhenTheyChange(CapturedOutput output) {
        for (int i = 0; i < 180; i++) {
            second("binance", NOW + i * 1_000, "BTC", "CAT", "1000CAT");
        }
        assertEquals(1, warnings(output), output.getAll());

        for (int i = 180; i < 300; i++) {
            second("binance", NOW + i * 1_000, "BTC", "CAT", "1000CAT", "BABYDOGE", "1MBABYDOGE");
        }
        assertEquals(2, warnings(output), output.getAll());
        assertEquals(1, output.getAll().lines().filter(line -> line.endsWith("apart: BABYDOGE CAT")).count());
    }

    private static long warnings(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("coins on binance have the same ticker")).count();
    }

    private void second(String exchange, long startMs, String... bases) {
        Set<Instrument> pairs = Set.copyOf(List.of(bases).stream()
                .map(base -> new Instrument(exchange, base + "USDT", base, "USDT")).toList());
        watch.closed(new ClosedSecond(exchange, 0, startMs, pairs, Map.of(), Set.of()));
    }
}

package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class HeartbeatTest {

    private static final long NOW = Instant.parse("2026-12-28T10:00:00Z").toEpochMilli();

    private final LiveWatch watch = new LiveWatch(new MarketWatch(
            new TreeMap<>(CoinsFile.read(Set.of("binance", "bybit")).byExchange()), new CoinRules(Set.of(), Set.of()),
            new DetectionSettings(List.of(new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1)), 250_000, 25_000, 10, 5,
                    0.6, 1, 2, 6, 12, 0.5, 0.25, new BusyPeriods(3, 60, 0.15, 2)),
            UUID::randomUUID, event -> { }, link -> { }, detection -> { }));

    @Test
    void noneBeforeTheWarmUpEnds() {
        second(NOW, 0);
        assertEquals(Optional.empty(), heartbeat(NOW + 1_000));

        ready();
        assertEquals(Optional.empty(), heartbeat(NOW + 1_000), "no second was evaluated");

        second(NOW + 1_000, 0);
        assertEquals(status(NOW + 2_000, true), heartbeat(NOW + 2_000));
    }

    @Test
    void isDown15SecondsAfterTheLastSecond() {
        ready();
        second(NOW, 0);

        assertEquals(status(NOW + 16_000, true), heartbeat(NOW + 16_000));
        assertEquals(status(NOW + 16_001, false), heartbeat(NOW + 16_001));
    }

    @Test
    void isDownIfMostPairsAreUnknown() {
        ready();
        second(NOW, 2);
        assertEquals(status(NOW + 1_000, true), heartbeat(NOW + 1_000));

        second(NOW + 1_000, 3);
        assertEquals(status(NOW + 2_000, false), heartbeat(NOW + 2_000));
    }

    @Test
    void namesTheExchangeThatIsSilent() {
        ready("binance");
        ready("bybit");
        second("bybit", NOW, 0);
        for (int i = 0; i <= 16; i++) {
            second("binance", NOW + i * 1_000, 0);
        }

        assertEquals(status(NOW + 16_000, true, true), heartbeat(NOW + 16_000));
        assertEquals(status(NOW + 17_000, true, false), heartbeat(NOW + 17_000));

        second("bybit", NOW + 17_000, 0);
        assertEquals(status(NOW + 18_000, true, true), heartbeat(NOW + 18_000));
    }

    @Test
    void anExchangeThatIsNotWarmIsDown() {
        ready("binance");
        second("binance", NOW, 0);
        second("bybit", NOW + 1_000, 0);
        assertEquals(status(NOW + 2_000, true, false), heartbeat(NOW + 2_000));

        ready("bybit");
        second("binance", NOW + 2_000, 0);
        assertEquals(status(NOW + 3_000, true, true), heartbeat(NOW + 3_000));
    }

    /** The scanner lives, so the page should hear that it is not well. */
    @Test
    void isDownIfTheDetectionCouldNotBegin() {
        assertThrows(NullPointerException.class, () -> watch.start("binance", Resumed.NOTHING, null));
        second(NOW, 0);
        assertEquals(status(NOW + 1_000, false), heartbeat(NOW + 1_000));

        ready();
        second(NOW + 1_000, 0);
        assertEquals(status(NOW + 2_000, true), heartbeat(NOW + 2_000));
    }

    private void ready() {
        ready("binance");
    }

    private void ready(String exchange) {
        watch.start(exchange, Resumed.NOTHING, pairs(exchange).stream()
                .collect(Collectors.toMap(pair -> pair, pair -> OptionalLong.empty())));
    }

    private void second(long startMs, int unknown) {
        second("binance", startMs, unknown);
    }

    private void second(String exchange, long startMs, int unknown) {
        Set<Instrument> pairs = pairs(exchange);
        watch.closed(new ClosedSecond(exchange, 0, startMs, pairs, Map.of(),
                Set.copyOf(pairs.stream().limit(unknown).toList())));
    }

    private Optional<ScannerStatus> heartbeat(long nowMs) {
        return new Heartbeat(watch, () -> 4,
                Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)).status();
    }

    /** While Bybit is not there. */
    private static Optional<ScannerStatus> status(long nowMs, boolean up) {
        return status(nowMs, up, false);
    }

    private static Optional<ScannerStatus> status(long nowMs, boolean binance, boolean bybit) {
        return Optional.of(new ScannerStatus(Instant.ofEpochMilli(nowMs), 4,
                List.of(new ExchangeStatus("binance", binance), new ExchangeStatus("bybit", bybit))));
    }

    private static Set<Instrument> pairs(String exchange) {
        return Stream.of("BTC", "ETH", "SOL", "XRP")
                .map(base -> pair(exchange, base)).collect(Collectors.toSet());
    }

    private static Instrument pair(String exchange, String base) {
        return new Instrument(exchange, base + "USDT", base, "USDT");
    }
}

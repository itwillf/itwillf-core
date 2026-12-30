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
import org.junit.jupiter.api.Test;

class HeartbeatTest {

    private static final long NOW = Instant.parse("2026-12-28T10:00:00Z").toEpochMilli();
    private static final Set<Instrument> PAIRS = Set.of(pair("BTC"), pair("ETH"), pair("SOL"), pair("XRP"));

    private final LiveWatch watch = new LiveWatch(new MarketWatch(
            new TreeMap<>(CoinsFile.read(Set.of("binance")).byExchange()), new CoinRules(Set.of(), Set.of()),
            new DetectionSettings(List.of(new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1)), 250_000, 25_000, 10, 5,
                    0.6, 1, 2, 6, 12, 0.25, new BusyPeriods(3, 60, 0.15, 2)),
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

    /** The scanner lives, so the page should hear that it is not well. */
    @Test
    void isDownIfTheDetectionCouldNotBegin() {
        assertThrows(NullPointerException.class, () -> watch.start(List.of(), null));
        second(NOW, 0);
        assertEquals(status(NOW + 1_000, false), heartbeat(NOW + 1_000));

        ready();
        second(NOW + 1_000, 0);
        assertEquals(status(NOW + 2_000, true), heartbeat(NOW + 2_000));
    }

    private void ready() {
        watch.start(List.of(), Map.of(pair("BTC"), OptionalLong.empty(), pair("ETH"), OptionalLong.empty(),
                pair("SOL"), OptionalLong.empty(), pair("XRP"), OptionalLong.empty()));
    }

    private void second(long startMs, int unknown) {
        watch.closed(new ClosedSecond("binance", 0, startMs, PAIRS, Map.of(),
                Set.copyOf(PAIRS.stream().limit(unknown).toList())));
    }

    private Optional<ScannerStatus> heartbeat(long nowMs) {
        return new Heartbeat("binance", watch, () -> 4,
                Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)).status();
    }

    private static Optional<ScannerStatus> status(long nowMs, boolean up) {
        return Optional.of(new ScannerStatus(Instant.ofEpochMilli(nowMs), 4,
                List.of(new ExchangeStatus("binance", up))));
    }

    private static Instrument pair(String base) {
        return new Instrument("binance", base + "USDT", base, "USDT");
    }
}

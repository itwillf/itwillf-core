package com.itwillf.core.detect;

import static com.itwillf.core.detect.Trading.pair;
import static com.itwillf.core.detect.TradingFloor.BTC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Each minimum, just under and just over, on one pair whose every trade is given. */
class DetectorMinimumsTest {

    private static final Instrument X = pair("X", "USDT");
    private static final Instrument WBTC = pair("WBTC", "USDT");

    @Test
    void move() {
        for (Window window : TestSettings.DEFAULT.windows()) {
            DetectionSettings only = with(window, 250_000, 25_000, 2);
            assertFalse(anyPrice(run(only, X, 5_000, window.minMove() - 0.0001, 5_000, 1)));
            assertTrue(anyPrice(run(only, X, 5_000, window.minMove() + 0.0001, 5_000, 1)));
            assertFalse(anyPrice(run(only, X, 5_000, 0.0001 - window.minMove(), 5_000, 1)));
            assertTrue(anyPrice(run(only, X, 5_000, -0.0001 - window.minMove(), 5_000, 1)));
        }
    }

    @Test
    void moveOfALeader() {
        for (Window window : TestSettings.DEFAULT.windows()) {
            DetectionSettings only = with(window, 250_000, 25_000, 2);
            assertFalse(anyPrice(run(only, BTC, 5_000, window.minMoveLeader() - 0.0001, 5_000, 1)));
            assertTrue(anyPrice(run(only, BTC, 5_000, window.minMoveLeader() + 0.0001, 5_000, 1)));
        }
    }

    @Test
    void dayVolume() {
        DetectionSettings settings = with(TestSettings.DEFAULT.windows().getFirst(), 250_000, 0, 2);
        assertFalse(anyPrice(run(settings, X, 249_000.0 / 86_400, 0.05, 249_000.0 / 86_400, 1)));
        assertTrue(anyPrice(run(settings, X, 251_000.0 / 86_400, 0.05, 251_000.0 / 86_400, 1)));
    }

    @Test
    void windowVolume() {
        DetectionSettings settings = with(TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2);
        assertFalse(anyPrice(run(settings, X, 2_000, 0.05, 2_490, 1)));
        assertTrue(anyPrice(run(settings, X, 2_000, 0.05, 2_510, 1)));
    }

    @Test
    void windowTrades() {
        DetectionSettings settings = with(TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2);
        // One second in ten without a trade leaves 9 of them.
        assertFalse(anyPrice(run(settings, X, 5_000, 0.05, 5_000, 0)));
        assertTrue(anyPrice(run(settings, X, 5_000, 0.05, 5_000, 1)));
    }

    @Test
    void volumeMultiple() {
        DetectionSettings settings = with(TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2);
        assertEquals(List.of(), run(settings, X, 1_000, 0, 4_950, 1));
        List<Detection> found = run(settings, X, 1_000, 0, 5_050, 1);
        assertEquals(5.05, found.getFirst().multiple(), 1e-6);
        assertTrue(found.getFirst().volume());
        assertFalse(found.getFirst().price());
        // The usual volume is spread 0 wide, so that the floor counts.
        assertEquals(Math.log(5.05) / 0.6, found.getFirst().volumeScore(), 0.4);
        assertEquals(found.getFirst().strength(),
                0.8 * (found.getFirst().volumeScore() + found.getFirst().priceScore() / 2), 1e-9);
    }

    @Test
    void volumeFactor() {
        DetectionSettings usual = with(TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2);
        DetectionSettings doubled = new DetectionSettings(usual.windows(), 250_000, 25_000, 10, 5, 0.6,
                2, 2, 6, 12, 0.5, 0.25, usual.busyPeriods());
        Detection once = run(usual, X, 1_000, 0.011, 10_000, 1).getLast();
        Detection twice = run(doubled, X, 1_000, 0.011, 10_000, 1).getLast();

        assertTrue(once.price() && once.volume());
        assertEquals(once.multiple(), twice.multiple());
        assertEquals(once.priceScore(), twice.priceScore());
        assertEquals(2 * once.volumeScore(), twice.volumeScore(), 1e-9);
        assertEquals(0.8 * (Math.max(twice.priceScore(), twice.volumeScore())
                + Math.min(twice.priceScore(), twice.volumeScore()) / 2), twice.strength(), 1e-9);
    }

    @Test
    void differenceOfATracker() {
        // BTC gains 3% within the same seconds.
        for (double difference : new double[] {0.0085, 0.0115}) {
            TradingFloor floor = floor(with(
                    TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2), WBTC, 5_000);
            floor.script(BTC, i -> bar(i < 15 ? 100 : 103, 60_000));
            floor.script(WBTC, i -> bar(i < 15 ? 100 : 103 + 100 * difference, 5_000));
            List<Detection> found = floor.run(19);

            assertEquals(difference > 0.01, found.stream().anyMatch(
                    d -> d.pair().equals(WBTC) && d.price()));
        }
    }

    @Test
    void confirmation() {
        DetectionSettings d = TestSettings.DEFAULT;
        for (int confirm : new int[] {0, 2, 5}) {
            TradingFloor floor = floor(new DetectionSettings(d.windows(), 250_000, 25_000, 10, 5, 0.6, 1,
                    confirm, 6, 12, 0.5, 0.25, d.busyPeriods()), X, 5_000);
            floor.script(X, i -> bar(i < 5 ? 1 : 1.05, 5_000));

            assertEquals(List.of(), floor.run(5 + confirm));
            assertEquals(1, floor.run(1).size());
        }
    }

    @Test
    void confirmationNeedsATradeInBetween() {
        TradingFloor floor = floor(TestSettings.DEFAULT, X, 50_000);
        floor.script(X, i -> i > 5 && i < 9 ? Bar.NONE
                : new Bar(1, 1.05, 1, i < 5 ? 1 : 1.05, 50_000, 0, 20));

        assertEquals(List.of(), floor.run(9));
        Detection found = floor.run(1).getFirst();

        assertEquals(floor.trading.nowMs() - 4_000 - found.windowSeconds() * 1_000L, found.startMs());
    }

    /**
     * The price changes once, a while after the volume did.
     *
     * @param usual  volume of a second in the past day
     * @param volume volume of a second now
     * @param tenth  trades in every tenth second; one in the others
     */
    private static List<Detection> run(DetectionSettings settings, Instrument pair, double usual,
                                       double change, double volume, int tenth) {
        TradingFloor floor = floor(settings, pair, usual);
        floor.script(pair, i -> i % 10 == 0 && tenth == 0 ? Bar.NONE
                : bar(price(pair) * (i < 315 ? 1 : 1 + change), volume));
        return floor.run(325).stream().filter(d -> d.pair().equals(pair)).toList();
    }

    private static double price(Instrument pair) {
        return pair.equals(X) ? 1 : 100;
    }

    private static TradingFloor floor(DetectionSettings settings, Instrument pair, double usual) {
        TradingFloor floor = new TradingFloor(settings);
        floor.trading.add(pair, 1, usual, 0);
        long nowMs = Trading.START;
        Bar[] bars = new Bar[60];
        Arrays.fill(bars, bar(1, usual * 60));
        for (int hour = 24; hour > 0; hour--) {
            floor.detector.history(new BarChunk(Trading.EXCHANGE, 60, nowMs - hour * 3_600_000L,
                    Map.of(pair, bars)));
        }
        floor.trading.history(floor.trading.pairs().stream().filter(p -> !p.equals(pair)).toList(),
                24 * 60).forEach(floor.detector::history);
        floor.ready(floor.trading.pairs());
        floor.script(pair, i -> bar(price(pair), usual));
        floor.run(305);
        return floor;
    }

    static DetectionSettings with(Window window, double dayVolume, double windowVolume,
                                          int confirm) {
        DetectionSettings d = TestSettings.DEFAULT;
        return new DetectionSettings(List.of(window), dayVolume, windowVolume, d.minWindowTrades(),
                d.minVolumeMultiple(), d.volumeFloor(), d.volumeFactor(), confirm, d.pageBar(), d.alertBar(),
                d.alertMove(), d.secondExchangeBonus(), d.busyPeriods());
    }

    private static boolean anyPrice(List<Detection> detections) {
        return detections.stream().anyMatch(Detection::price);
    }

    private static Bar bar(double price, double volume) {
        return new Bar(price, price, price, price, volume, 0, 1);
    }
}

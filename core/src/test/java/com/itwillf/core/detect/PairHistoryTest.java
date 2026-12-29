package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PairHistoryTest {

    private static final Instrument PAIR = new Instrument("binance", "AUSDT", "A", "USDT");
    private static final int[] WINDOWS = {10, 30, 60, 300};
    private static final int TEN = 10_000;
    private static final int MINUTE = 60_000;
    private static final int HOUR = 3_600_000;
    /** The start of an hour. */
    private static final long NOW = 1_800_000_000_000L;
    /** 25 hours before, the start of the generated bars. */
    private static final long START = NOW - 25 * HOUR;
    private static final int TENS = 25 * 360;
    private static final long LONG_AGO = 0;

    @Test
    void spreadOfARandomWalk() {
        // One day has only 288 windows of 5 minutes, too few to judge the method by.
        int days = 30;
        for (int window : WINDOWS) {
            double sum = 0;
            for (int seed = 0; seed < days; seed++) {
                sum += history(tens(walk(seed, 0.001))).normal(window, NOW, LONG_AGO)
                        .priceSpread();
            }
            double expected = 0.001 * Math.sqrt(window / 10.0);
            assertEquals(expected, sum / days, expected * 0.05, window + " s");
        }
    }

    @Test
    void aThinPairHasASpread() {
        Random random = new Random(1);
        Bar[] bars = new Bar[TENS];
        boolean ask = false;
        for (int i = 0; i < TENS; i++) {
            bars[i] = Bar.NONE;
            if (random.nextDouble() < 0.06) {
                ask = !ask;
                bars[i] = bar(ask ? 1.01 : 1.0, 100);
            }
        }

        double spread = history(tens(bars)).normal(10, NOW, LONG_AGO).priceSpread();

        assertEquals(0.005, spread, 0.0002);
        assertTrue(spread >= 0.005, () -> "" + spread);
    }

    @Test
    void volumeIsComparedWithItsMeanOnALogScale() {
        Random random = new Random(1);
        Bar[] bars = new Bar[TENS];
        for (int i = 0; i < TENS; i++) {
            bars[i] = bar(1, 1_000 * Math.exp(0.5 * random.nextGaussian()));
        }

        Normal normal = history(tens(bars)).normal(10, NOW, LONG_AGO);

        assertEquals(1_000 * Math.exp(0.125), normal.usualVolume(), 25);
        assertEquals(-0.125, normal.typicalLog(), 0.025);
        assertEquals(0.5, normal.volumeSpread(), 0.025);
        assertEquals(0, normal.priceSpread());
    }

    @Test
    void windowsWithoutTradesCountAsATenthOfTheUsualVolume() {
        Bar[] bars = new Bar[TENS];
        for (int i = 0; i < TENS; i++) {
            bars[i] = i % 3 == 0 ? bar(1, 300) : Bar.NONE;
        }

        Normal normal = history(tens(bars)).normal(10, NOW, LONG_AGO);

        assertEquals(100, normal.usualVolume(), 1e-3);
        assertEquals(Math.log(0.1), normal.typicalLog(), 1e-9);
        assertEquals(0, normal.volumeSpread());
    }

    @Test
    void aPairThatNeverTradedHasNumbersToo() {
        Bar[] bars = new Bar[TENS];
        Arrays.fill(bars, Bar.NONE);

        assertEquals(new Normal(0, 0, Math.log(0.1), 0),
                history(tens(bars)).normal(60, NOW, LONG_AGO));
    }

    @Test
    void theMeanVolumeNeedsOneKnownMinute() {
        Bar[] bars = new Bar[TENS];
        assertEquals(Double.NaN, history(tens(bars)).meanVolume(60, NOW, LONG_AGO));
        assertEquals(0, history(tens(bars)).knownUntilMs());

        Arrays.fill(bars, TENS - 60 * 6, TENS - 59 * 6, bar(1, 100));
        Arrays.fill(bars, TENS - 59 * 6, TENS - 58 * 6, bar(1, 200));
        PairHistory history = history(tens(bars));

        assertEquals(900, history.meanVolume(60, NOW, LONG_AGO));
        assertEquals(4_500, history.meanVolume(300, NOW, NOW - 2 * HOUR));
        assertEquals(1_200, history.meanVolume(60, NOW, NOW - 59 * MINUTE));
        assertEquals(NOW - 58 * MINUTE, history.knownUntilMs());
    }

    /** Everything known, everything but one bar, and a gap: each is counted in its own way. */
    @Test
    void agreesWithSortingEveryWindow() {
        Random random = new Random(1);
        for (int gap : new int[] {0, 1, 100}) {
            Bar[] bars = walk(gap, 0.001);
            for (int i = 0; i < TENS; i++) {
                if (random.nextDouble() < 0.4) {
                    bars[i] = Bar.NONE;
                }
            }
            Arrays.fill(bars, TENS / 2, TENS / 2 + gap, null);
            PairHistory history = history(tens(bars));
            for (int window : WINDOWS) {
                Normal normal = history.normal(window, NOW, LONG_AGO);
                double[] expected = sorted(bars, window / 10);
                assertEquals(expected[0], normal.priceSpread(), expected[0] * 0.02, window + " s");
                assertEquals(expected[1], normal.usualVolume(), expected[1] * 1e-6, window + " s");
                assertEquals(expected[2], normal.typicalLog(), 0.02, window + " s");
            }
        }
    }

    /** Spread, usual volume and typical logarithm of the past 24 hours without the last 15 min. */
    private static double[] sorted(Bar[] bars, int length) {
        List<Double> changes = new ArrayList<>();
        List<Double> volumes = new ArrayList<>();
        int first = TENS - 24 * 360 - 90;
        double before = 0;
        for (int i = 0; i < first; i++) {
            before = bars[i].trades() > 0 ? bars[i].close() : before;
        }
        for (int from = first; from < TENS - 90; from += length) {
            double volume = 0;
            double last = before;
            boolean known = true;
            for (int i = from; i < from + length; i++) {
                if (bars[i] == null) {
                    known = false;
                    last = 0;
                } else if (bars[i].trades() > 0) {
                    volume += bars[i].buyVolume() + bars[i].sellVolume();
                    last = bars[i].close();
                }
            }
            if (known) {
                volumes.add(volume);
                if (before > 0) {
                    changes.add(Math.abs(last / before - 1));
                }
            }
            before = last;
        }
        Collections.sort(changes);
        Collections.sort(volumes);
        double usual = volumes.stream().mapToDouble(v -> v).average().orElseThrow();
        return new double[] {Math.max(changes.get(changes.size() / 2) / 0.6745,
                changes.get(changes.size() * 95 / 100) / 1.96), usual,
                Math.log(Math.max(0.1, volumes.get(volumes.size() / 2) / usual))};
    }

    @Test
    void theLast15MinutesDoNotCount() {
        Bar[] bars = walk(1, 0.001);
        Bar[] busy = bars.clone();
        for (int i = TENS - 14 * 6; i < TENS; i++) {
            busy[i] = bar(bars[i].close(), 10_000);
        }

        for (int window : WINDOWS) {
            Normal before = history(tens(bars)).normal(window, NOW, LONG_AGO);
            assertEquals(before, history(tens(busy)).normal(window, NOW, LONG_AGO));
            assertNotEquals(before.usualVolume(), history(tens(busy))
                    .normal(window, NOW + 14 * MINUTE, LONG_AGO).usualVolume());
        }
    }

    @Test
    void whatIsOlderThan24HoursAnd15MinutesDoesNotCount() {
        Bar[] bars = walk(1, 0.001);
        Bar[] busy = bars.clone();
        // The 25 hours start 45 minutes before the first window.
        Arrays.fill(busy, 0, 45 * 6 - 1, bar(1, 10_000));

        for (int window : WINDOWS) {
            assertEquals(history(tens(bars)).normal(window, NOW, LONG_AGO),
                    history(tens(busy)).normal(window, NOW, LONG_AGO));
        }
    }

    @Test
    void chunksInAnyOrder() {
        Bar[] bars = walk(1, 0.001);
        Arrays.fill(bars, 2_000, 2_100, null);
        // As the exchange's own candles would, the minutes differ a little from our bars.
        Bar[] candles = walk(1, 0.001);
        for (int i = 0; i < TENS; i += 7) {
            candles[i] = bar(candles[i].close() * 1.0001, candles[i].buyVolume() * 1.001);
        }
        List<BarChunk> chunks = new ArrayList<>(tens(bars));
        chunks.addAll(hours(candles));
        PairHistory ordered = history(chunks);

        for (int seed = 0; seed < 5; seed++) {
            List<BarChunk> shuffled = new ArrayList<>(chunks);
            shuffled.addAll(chunks.subList(0, chunks.size() / 2));
            Collections.shuffle(shuffled, new Random(seed));
            PairHistory other = history(shuffled);

            for (int window : WINDOWS) {
                assertEquals(ordered.normal(window, NOW, LONG_AGO),
                        other.normal(window, NOW, LONG_AGO), window + " s");
            }
            assertEquals(ordered.volume24h(NOW), other.volume24h(NOW));
        }
    }

    @Test
    void anOldBlockDoesNotReplaceANewOne() {
        PairHistory history = history(tens(walk(1, 0.001)));
        Normal before = history.normal(60, NOW, LONG_AGO);

        for (BarChunk old : tens(walk(2, 0.01))) {
            history.add(new BarChunk("binance", 10, old.startMs() - 25 * HOUR,
                    Map.of(PAIR, minuteOf(bar(5, 1e6)))));
        }

        assertEquals(before, history.normal(60, NOW, LONG_AGO));
    }

    @Test
    void theHistoryMovesOnWithTime() {
        Bar[] bars = walk(1, 0.001);
        PairHistory history = history(tens(walk(2, 0.01)));
        for (BarChunk chunk : tens(bars)) {
            history.add(new BarChunk("binance", 10, chunk.startMs() + 40L * HOUR,
                    Map.of(PAIR, bars(chunk))));
        }

        for (int window : WINDOWS) {
            assertEquals(history(tens(bars)).normal(window, NOW, LONG_AGO),
                    history.normal(window, NOW + 40L * HOUR, LONG_AGO));
        }
    }

    @Test
    void aGapIsLeftOut() {
        Bar[] whole = walk(1, 0.001);
        Bar[] gap = whole.clone();
        Arrays.fill(gap, 3_000, 3_360, null);
        Bar[] jump = gap.clone();
        for (int i = 3_360; i < TENS; i++) {
            jump[i] = bar(jump[i].close() * 1.1, jump[i].buyVolume());
        }

        double expected = spread(whole, 10);
        assertEquals(expected, spread(jump, 10), expected * 0.01);
        for (int window : WINDOWS) {
            // The jump itself changes nothing beyond rounding.
            assertEquals(spread(gap, window), spread(jump, window), spread(gap, window) * 1e-3);
        }
    }

    @Test
    void afterAGapAChangeIsMeasuredWithinTheWindow() {
        // At the end every other window of 30 s is unknown, and the known ones rise by 2%. Before,
        // nothing trades, so that enough bars are known to judge short windows by themselves.
        Bar[] bars = new Bar[TENS];
        for (int i = 0; i < TENS; i += 6) {
            bars[i] = bar(1.00, 100);
            bars[i + 1] = bar(1.02, 100);
            bars[i + 2] = Bar.NONE;
        }
        Arrays.fill(bars, 0, TENS * 4 / 5, Bar.NONE);
        Bar[] quiet = bars.clone();
        for (int i = TENS * 4 / 5; i < TENS; i++) {
            quiet[i] = bars[i] == null ? null : bar(1, 100);
        }

        assertEquals(0.02 / 1.96, spread(bars, 30), 0.0003);
        assertEquals(0, spread(quiet, 30));
    }

    @Test
    void aChangeSpansWindowsWithoutTrades() {
        Bar[] bars = new Bar[TENS];
        for (int i = 0; i < TENS; i++) {
            bars[i] = i % 10 == 0 ? bar(i % 20 == 0 ? 1.00 : 1.02, 100) : Bar.NONE;
        }

        assertEquals(0.02 / 1.96, spread(bars, 10), 0.0003);
    }

    @Test
    void shortWindowsFromMinutes() {
        PairHistory history = history(hours(walk(1, 0.001)));
        Normal minute = history.normal(60, NOW, LONG_AGO);

        assertEquals(new Normal(minute.priceSpread() * Math.sqrt(10 / 60.0),
                        minute.usualVolume() * 10 / 60, minute.typicalLog(),
                        minute.volumeSpread()),
                history.normal(10, NOW, LONG_AGO));
        assertEquals(minute.priceSpread() * Math.sqrt(0.5),
                history.normal(30, NOW, LONG_AGO).priceSpread(), 1e-12);
    }

    @Test
    void shortWindowsStandAloneFrom20HoursOfTenSecondBars() {
        List<BarChunk> tens = tens(walk(1, 0.001));
        int firstCounted = 45;
        List<BarChunk> chunks = new ArrayList<>(hours(walk(1, 0.001)));
        chunks.addAll(tens.subList(firstCounted, firstCounted + 20 * 60 - 1));
        PairHistory history = history(chunks);
        double derived = history.normal(60, NOW, LONG_AGO).priceSpread() * Math.sqrt(1 / 6.0);
        assertEquals(derived, history.normal(10, NOW, LONG_AGO).priceSpread(), 1e-12);

        history.add(tens.get(firstCounted + 20 * 60 - 1));

        double alone = history(tens).normal(10, NOW, LONG_AGO).priceSpread();
        assertEquals(alone, history.normal(10, NOW, LONG_AGO).priceSpread(), alone * 0.03);
        assertNotEquals(derived, history.normal(10, NOW, LONG_AGO).priceSpread(), 1e-9);
    }

    @Test
    void tenSecondBarsFillTheMinutes() {
        Bar[] bars = walk(1, 0.001);

        for (int window : new int[] {60, 300}) {
            assertEquals(history(hours(bars)).normal(window, NOW, LONG_AGO),
                    history(tens(bars)).normal(window, NOW, LONG_AGO));
        }
    }

    @Test
    void twoHalvesOfAMinuteMakeOne() {
        Bar bar = bar(1, 100);
        PairHistory history = new PairHistory(PAIR);
        history.add(new BarChunk("binance", 10, START,
                Map.of(PAIR, new Bar[] {bar, bar, bar, null, null, null})));
        assertEquals(0, history.knownMinutes(START, NOW));

        history.add(new BarChunk("binance", 10, START,
                Map.of(PAIR, new Bar[] {null, null, bar, bar, bar, bar})));

        assertEquals(1, history.knownMinutes(START, NOW));
        assertEquals(600, history.volume24h(START + MINUTE));
    }

    @Test
    void aYoungPairLeavesOutOnlyTheLastWindow() {
        long listed = NOW - 3 * HOUR;
        Bar[] bars = new Bar[TENS];
        Arrays.fill(bars, bar(1, 100));
        Arrays.fill(bars, 0, 22 * 360, Bar.NONE);
        Bar[] lastMinute = bars.clone();
        Arrays.fill(lastMinute, TENS - 6, TENS, bar(1, 1e6));
        Bar[] minuteBefore = bars.clone();
        Arrays.fill(minuteBefore, TENS - 12, TENS - 6, bar(1, 1e6));

        // Nothing from before the listing counts, or the usual volume would be lower.
        assertEquals(600, history(tens(bars)).normal(60, NOW, listed).usualVolume());
        assertEquals(600, history(tens(lastMinute)).normal(60, NOW, listed).usualVolume());
        assertNotEquals(600, history(tens(minuteBefore)).normal(60, NOW, listed).usualVolume());
    }

    @Test
    void theWindowOfTheFirstTradeDoesNotCount() {
        long listed = NOW - 3 * HOUR + 30_000;
        Bar[] bars = new Bar[TENS];
        Arrays.fill(bars, bar(1, 100));
        Arrays.fill(bars, 22 * 360, 22 * 360 + 6, bar(1, 1e6));

        assertEquals(600, history(tens(bars)).normal(60, NOW, listed).usualVolume());
    }

    @Test
    void needs60KnownWindows() {
        Bar[] bars = new Bar[TENS];
        // The youngest pair with 60 minutes before the one that is left out.
        long listed = NOW - 61 * MINUTE;
        Arrays.fill(bars, TENS - 61 * 6, TENS, bar(1, 100));
        assertNotNull(history(tens(bars)).normal(60, NOW, listed));
        assertNotNull(history(tens(bars)).normal(10, NOW, listed));
        assertNull(history(tens(bars)).normal(300, NOW, listed));

        bars[TENS - 100] = null;
        assertNull(history(tens(bars)).normal(60, NOW, listed));
        assertNull(history(tens(bars)).normal(10, NOW, listed));
        assertNull(new PairHistory(PAIR).normal(60, NOW, LONG_AGO));
    }

    @Test
    void anUnknownSecondTakesOutItsBars() {
        PairHistory history = history(tens(walk(1, 0.001)));
        assertEquals(1_440, history.knownMinutes(NOW - 24 * HOUR, NOW));
        double volume = history.volume24h(NOW);

        history.unknown(NOW - HOUR + 17_000);

        assertEquals(1_439, history.knownMinutes(NOW - 24 * HOUR, NOW));
        assertEquals(volume - 600, history.volume24h(NOW), 1e-6);

        history.add(hours(walk(1, 0.001)).getLast());
        assertEquals(1_440, history.knownMinutes(NOW - 24 * HOUR, NOW));
    }

    @Test
    void anUnknownSecondOutsideTheHistoryChangesNothing() {
        PairHistory history = history(tens(walk(1, 0.001)));

        history.unknown(NOW - 100L * HOUR);
        history.unknown(NOW + 100L * HOUR);

        assertEquals(1_440, history.knownMinutes(NOW - 24 * HOUR, NOW));
    }

    @Test
    void onlyWholeMinutesCount() {
        PairHistory history = history(tens(walk(1, 0.001)));

        assertEquals(2, history.knownMinutes(NOW - 3 * MINUTE, NOW - MINUTE));
        assertEquals(1, history.knownMinutes(NOW - 3 * MINUTE + 1, NOW - MINUTE));
        assertEquals(1, history.knownMinutes(NOW - 3 * MINUTE, NOW - MINUTE - 1));
        assertEquals(0, history.knownMinutes(NOW, NOW - HOUR));
        assertEquals(0, history.knownMinutes(NOW, NOW + HOUR));
        assertEquals(1_470, history.knownMinutes(0, Long.MAX_VALUE));
    }

    @Test
    void volumeOf24Hours() {
        PairHistory history = history(tens(walk(1, 0.001)));

        assertEquals(1_440 * 600, history.volume24h(NOW), 1e-6);
        assertEquals(1_430 * 600, history.volume24h(NOW + 10 * MINUTE), 1e-6);
        assertEquals(0, new PairHistory(PAIR).volume24h(NOW));
    }

    @Test
    void aBlockWithoutThePairChangesNothing() {
        PairHistory history = history(tens(walk(1, 0.001)));

        history.add(new BarChunk("binance", 60, NOW + 100L * HOUR, Map.of()));

        assertEquals(1_440, history.knownMinutes(NOW - 24 * HOUR, NOW));
    }

    @Test
    void rejectsAWindowThatBarsCannotFill() {
        PairHistory history = new PairHistory(PAIR);

        assertThrows(IllegalArgumentException.class, () -> history.normal(15, NOW, LONG_AGO));
        assertThrows(IllegalArgumentException.class, () -> history.normal(90, NOW, LONG_AGO));
    }

    private static double spread(Bar[] bars, int window) {
        return history(tens(bars)).normal(window, NOW, LONG_AGO).priceSpread();
    }

    /** 25 hours of 10 s bars; {@code spread} is the standard deviation of the change of each. */
    private static Bar[] walk(int seed, double spread) {
        Random random = new Random(seed);
        Bar[] bars = new Bar[TENS];
        double price = 1;
        for (int i = 0; i < TENS; i++) {
            price *= Math.exp(spread * random.nextGaussian());
            bars[i] = bar(price, 100);
        }
        return bars;
    }

    private static Bar bar(double price, double volume) {
        return new Bar(price, price, price, price, volume, 0, 1);
    }

    private static Bar[] minuteOf(Bar bar) {
        Bar[] bars = new Bar[6];
        Arrays.fill(bars, bar);
        return bars;
    }

    private static Bar[] bars(BarChunk minute) {
        Bar[] bars = new Bar[6];
        Arrays.setAll(bars, i -> minute.bar(PAIR, i));
        return bars;
    }

    private static List<BarChunk> tens(Bar[] bars) {
        List<BarChunk> chunks = new ArrayList<>();
        for (int i = 0; i < bars.length; i += 6) {
            chunks.add(new BarChunk("binance", 10, START + (long) i * TEN,
                    Map.of(PAIR, Arrays.copyOfRange(bars, i, i + 6))));
        }
        return chunks;
    }

    private static List<BarChunk> hours(Bar[] bars) {
        List<BarChunk> minutes = tens(bars);
        List<BarChunk> chunks = new ArrayList<>();
        for (int i = 0; i < minutes.size(); i += 60) {
            chunks.add(BarChunk.hour(minutes.get(i).startMs(), minutes.subList(i, i + 60)));
        }
        return chunks;
    }

    private static PairHistory history(List<BarChunk> chunks) {
        PairHistory history = new PairHistory(PAIR);
        chunks.forEach(history::add);
        return history;
    }
}

package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Bar;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PairWindowsTest {

    private static final long T = 1_800_000_000L;

    private final PairWindows windows = new PairWindows();

    @Test
    void sumsAndPricesOfAWindow() {
        windows.add(T, bar(1, 2, 10, 5));
        windows.add(T + 1, Bar.NONE);
        windows.add(T + 2, bar(3, 4, 20, 0));

        assertTrue(windows.isKnown(T, T + 3));
        assertEquals(35, windows.volume(T, T + 3));
        assertEquals(20, windows.volume(T + 1, T + 3));
        assertEquals(30, windows.buyVolume(T, T + 3));
        assertEquals(4, windows.trades(T, T + 3));
        assertEquals(2, windows.price(T + 1));
        assertEquals(4, windows.price(T + 2));
        assertEquals(Double.NaN, windows.price(T + 3));
        assertEquals(1.0, windows.change(T + 1, T + 3));
        // Nothing is known before the first second.
        assertFalse(windows.isKnown(T - 1, T + 3));
        assertEquals(3.0, windows.change(T, T + 3));
    }

    @Test
    void agreesWithAddingUpForLongerThanItKeeps() {
        Random random = new Random(1);
        Bar[] bars = new Bar[1_500];
        for (int i = 0; i < bars.length; i++) {
            bars[i] = random.nextInt(3) == 0 ? Bar.NONE
                    : bar(1 + random.nextDouble(), 1 + random.nextDouble(), random.nextInt(9), 1);
            windows.add(T + i, bars[i]);
            for (int length : new int[] {10, 300}) {
                if (i >= length) {
                    Bar sum = Bar.NONE;
                    for (int k = i - length + 1; k <= i; k++) {
                        sum = sum.then(bars[k]);
                    }
                    long from = T + i - length + 1;
                    assertTrue(windows.isKnown(from, T + i + 1));
                    assertEquals(sum.trades(), windows.trades(from, T + i + 1));
                    assertEquals(sum.buyVolume(), windows.buyVolume(from, T + i + 1), 1e-6);
                    assertEquals(sum.buyVolume() + sum.sellVolume(),
                            windows.volume(from, T + i + 1), 1e-6);
                }
            }
        }
        assertTrue(windows.isKnown(T + 1_500 - 361, T + 1_500));
        assertFalse(windows.isKnown(T + 1_500 - 362, T + 1_500));
    }

    @Test
    void nothingDependsOnWhenSomebodyLooks() {
        for (int silence : new int[] {1, 100, 361, 362, 363, 511, 512, 513, 2_000}) {
            PairWindows watched = new PairWindows();
            PairWindows left = new PairWindows();
            long second = T;
            for (Bar bar : new Bar[] {bar(1, 2, 10, 5), bar(3, 4, 20, 0), null, bar(5, 6, 30, 1)}) {
                for (PairWindows each : new PairWindows[] {watched, left}) {
                    each.add(second, bar);
                }
                for (int i = 1; i <= silence; i++) {
                    watched.add(second + i, Bar.NONE);
                    watched.price(second + i);
                    left.add(second + i, Bar.NONE);
                }
                second += silence + 1;
                for (long from : new long[] {second - 1, second - 60, second - 300}) {
                    assertEquals(watched.isKnown(from, second), left.isKnown(from, second));
                    if (watched.isKnown(from, second)) {
                        assertEquals(watched.volume(from, second), left.volume(from, second));
                        assertEquals(watched.trades(from, second), left.trades(from, second));
                        assertEquals(watched.startPrice(from, second), left.startPrice(from, second));
                        assertEquals(watched.otherStartPrice(from, second),
                                left.otherStartPrice(from, second));
                    }
                }
                assertEquals(watched.price(second - 1), left.price(second - 1), silence + " s");
            }
        }
    }

    @Test
    void secondsThatNeverCameAreUnknown() {
        windows.add(T, bar(1, 1, 1, 1));
        windows.add(T + 3, bar(2, 3, 1, 1));

        assertTrue(windows.isKnown(T, T + 1));
        assertFalse(windows.isKnown(T, T + 4));
        assertFalse(windows.isKnown(T + 2, T + 4));
        assertTrue(windows.isKnown(T + 3, T + 4));
        // From its own first trade, not from the one before the gap.
        assertEquals(0.5, windows.change(T + 3, T + 4));

        windows.add(T + 5_000, bar(7, 7, 1, 1));

        assertFalse(windows.isKnown(T + 3, T + 4));
        assertEquals(Double.NaN, windows.price(T + 4_999));
        assertEquals(7, windows.price(T + 5_000));
    }

    @Test
    void aSecondCountsOnce() {
        assertTrue(windows.add(T, bar(1, 1, 1, 1)));
        assertFalse(windows.add(T, bar(2, 2, 5, 5)));
        assertFalse(windows.add(T - 1, null));

        assertEquals(2, windows.volume(T, T + 1));
        assertEquals(T, windows.last());
    }

    @Test
    void aCorrectionBreaksThePriceUntilTheNextTrade() {
        windows.add(T, bar(1, 1, 1, 1));
        windows.add(T + 1, bar(2, 2, 1, 1));
        windows.add(T + 2, Bar.NONE);
        windows.add(T + 3, bar(3, 3, 1, 1));
        windows.add(T + 4, Bar.NONE);

        windows.unknown(T + 1);

        assertFalse(windows.isKnown(T, T + 5));
        assertTrue(windows.isKnown(T, T + 1));
        assertTrue(windows.isKnown(T + 2, T + 5));
        assertEquals(Double.NaN, windows.price(T + 2));
        assertEquals(3, windows.price(T + 4));
        assertEquals(0, windows.change(T + 2, T + 5));
        assertEquals(2, windows.volume(T + 2, T + 5));
    }

    @Test
    void aCorrectionOfWhatIsNoLongerKeptBreaksThePriceToo() {
        windows.add(T, bar(1, 1, 1, 1));
        for (int i = 1; i < 500; i++) {
            windows.add(T + i, Bar.NONE);
        }
        assertEquals(1, windows.price(T + 499));

        windows.unknown(T + 50);

        assertEquals(Double.NaN, windows.price(T + 499));
        assertTrue(windows.isKnown(T + 200, T + 500));
    }

    @Test
    void theOtherStartPriceIsOneTradeEarlier() {
        windows.add(T, bar(1, 1, 1, 0));
        windows.add(T + 1, bar(5, 5, 1, 0));
        windows.add(T + 2, Bar.NONE);
        windows.add(T + 3, bar(2, 2, 1, 0));
        windows.add(T + 4, bar(3, 3, 1, 0));

        assertEquals(5, windows.startPrice(T + 3, T + 5));
        assertEquals(1, windows.otherStartPrice(T + 3, T + 5));
        // Nothing is known before T, so it is one trade later there.
        assertEquals(1, windows.startPrice(T, T + 5));
        assertEquals(5, windows.otherStartPrice(T, T + 5));
        assertEquals(1, windows.startPrice(T + 1, T + 5));
        assertEquals(5, windows.otherStartPrice(T + 1, T + 5));
    }

    private static Bar bar(double open, double close, double buy, double sell) {
        return new Bar(open, Math.max(open, close), Math.min(open, close), close, buy, sell, 2);
    }
}

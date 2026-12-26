package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class BarTest {

    private static final long T0 = 1_750_000_000_000L;

    @Test
    void aBuyCountsAsBuyVolume() {
        Bar bar = Bar.of(new Trade("binance", "XYZUSDT", 2.0, 3.0, Side.BUY, T0, 1L));

        assertEquals(new Bar(2.0, 2.0, 2.0, 2.0, 6.0, 0.0, 1), bar);
    }

    @Test
    void aSellCountsAsSellVolume() {
        Bar bar = Bar.of(new Trade("binance", "XYZUSDT", 2.0, 3.0, Side.SELL, T0, 1L));

        assertEquals(new Bar(2.0, 2.0, 2.0, 2.0, 0.0, 6.0, 1), bar);
    }

    @Test
    void joiningKeepsFirstOpenAndLastClose() {
        Bar first = new Bar(10.0, 12.0, 9.0, 11.0, 100.0, 0.0, 3);
        Bar later = new Bar(11.0, 15.0, 8.0, 13.0, 0.0, 50.0, 2);

        assertEquals(new Bar(10.0, 15.0, 8.0, 13.0, 100.0, 50.0, 5), first.then(later));
        // The other way round, the extremes come from the other bar.
        assertEquals(new Bar(11.0, 15.0, 8.0, 11.0, 100.0, 50.0, 5), later.then(first));
    }

    @Test
    void joiningWithNoneChangesNothing() {
        Bar bar = new Bar(10.0, 12.0, 9.0, 11.0, 100.0, 50.0, 5);

        assertEquals(bar, bar.then(Bar.NONE));
        assertEquals(bar, Bar.NONE.then(bar));
    }
}

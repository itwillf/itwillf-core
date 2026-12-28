package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NormalTest {

    private static final Normal TYPICAL = new Normal(0.004, 1_000, -0.5, 0.8);
    private static final Normal OWN = new Normal(0.010, 50, -1.5, 1.2);

    @Test
    void blend() {
        assertEquals(new Normal(0.004, 50, -0.5, 0.8), Normal.blend(TYPICAL, OWN, 0));

        Normal halfway = Normal.blend(TYPICAL, OWN, 12);
        assertEquals(0.007, halfway.priceSpread(), 1e-12);
        assertEquals(50, halfway.usualVolume());
        assertEquals(-1.0, halfway.typicalLog(), 1e-12);
        assertEquals(1.0, halfway.volumeSpread(), 1e-12);

        assertEquals(OWN, Normal.blend(TYPICAL, OWN, 24));
        assertEquals(OWN, Normal.blend(TYPICAL, OWN, 1_000));
    }

    @Test
    void aFirstTradeAheadOfTheClockCountsAsNow() {
        assertEquals(Normal.blend(TYPICAL, OWN, 0), Normal.blend(TYPICAL, OWN, -0.1));
    }
}

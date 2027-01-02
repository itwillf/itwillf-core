package com.itwillf.adapters.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RecentIdsTest {

    private static final long NOW = 1_800_000_000_000L;

    private final RecentIds ids = new RecentIds();

    /** More than are remembered without a second connection. */
    private void addMany(long from, long timeMs, boolean overlapping) {
        for (long id = from; id < from + 1_000; id++) {
            ids.add(id, timeMs, timeMs, overlapping);
        }
    }

    @Test
    void keepsEveryIdUntilTheNextConnectionHasCaughtUp() {
        ids.add(1, NOW, NOW, true);
        addMany(1_000, NOW + 5, true);
        ids.add(2, NOW + 5, NOW + 6, false);
        assertTrue(ids.contains(1));

        ids.add(3, NOW + 6, NOW + 6, false);
        assertFalse(ids.contains(1));
        assertTrue(ids.contains(3));
    }

    @Test
    void aTimeFarAheadDoesNotKeepTheIdsForEver() {
        ids.add(1, Long.MAX_VALUE, NOW, true);
        addMany(1_000, NOW, true);

        ids.add(2, NOW + 10_001, NOW + 10_001, false);

        assertFalse(ids.contains(1));
    }
}

package com.itwillf.adapters.common;

import com.itwillf.core.market.SecondBars;
import java.util.HashSet;
import java.util.Set;

/** The last trades of a pair whose ids have no order, to recognise a repetition. */
final class RecentIds {

    private static final int REMEMBERED = 256;

    /** A ring, because there may be thousands of trades a second. */
    private final long[] ids = new long[REMEMBERED];
    private int count;
    private int oldest;
    /**
     * Every id since a second connection was opened, which will repeat them all. Null if there is
     * none, or if it has caught up.
     */
    private Set<Long> duringOverlap;
    /** The latest time of those trades. */
    private long newestMs;

    boolean contains(long id) {
        for (int i = 0; i < count; i++) {
            if (ids[i] == id) {
                return true;
            }
        }
        return duringOverlap != null && duringOverlap.contains(id);
    }

    /**
     * Adds an id that is not there yet. Without a second connection, a trade later than all of the
     * overlap means that the present one has caught up with the one before. A new trade that is
     * older does not: the one before may have missed it.
     */
    void add(long id, long tradeMs, long receivedMs, boolean overlapping) {
        // A time far ahead is not believable, and would keep the ids until then.
        long timeMs = Math.min(tradeMs, receivedMs + SecondBars.MAX_AHEAD_MS);
        if (count < REMEMBERED) {
            ids[count++] = id;
        } else {
            ids[oldest] = id;
            oldest = (oldest + 1) % REMEMBERED;
        }
        if (overlapping) {
            if (duringOverlap == null) {
                duringOverlap = new HashSet<>();
                newestMs = timeMs;
            }
            duringOverlap.add(id);
            newestMs = Math.max(newestMs, timeMs);
        } else if (timeMs > newestMs) {
            duringOverlap = null;
        }
    }
}

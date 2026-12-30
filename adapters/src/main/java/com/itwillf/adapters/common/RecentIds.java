package com.itwillf.adapters.common;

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

    boolean contains(long id) {
        for (int i = 0; i < count; i++) {
            if (ids[i] == id) {
                return true;
            }
        }
        return duringOverlap != null && duringOverlap.contains(id);
    }

    /**
     * Adds an id that is not there yet. Without a second connection, a new trade means that the
     * present one has caught up with the one before, because trades come in the same order on both.
     */
    void add(long id, boolean overlapping) {
        if (count < REMEMBERED) {
            ids[count++] = id;
        } else {
            ids[oldest] = id;
            oldest = (oldest + 1) % REMEMBERED;
        }
        if (!overlapping) {
            duringOverlap = null;
        } else {
            if (duringOverlap == null) {
                duringOverlap = new HashSet<>();
            }
            duringOverlap.add(id);
        }
    }
}

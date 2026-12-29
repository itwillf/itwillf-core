package com.itwillf.core.detect;

/** Seconds in a row in which one window of a pair met the same conditions. */
final class Streak {

    private static final long NONE = Long.MIN_VALUE;

    private long since = NONE;
    /** 1 or -1; 0 where there is no direction. */
    private int direction;
    private boolean confirmed;
    /** Dollars at the start of the window of its first second. */
    private double startPrice;

    void end() {
        since = NONE;
        confirmed = false;
    }

    /** Whether it goes on in this direction. If not, {@link #begin} has to follow. */
    boolean goesOn(int newDirection) {
        return since != NONE && direction == newDirection;
    }

    void begin(long second, int newDirection, double newStartPrice) {
        since = second;
        direction = newDirection;
        startPrice = newStartPrice;
        confirmed = false;
    }

    /** A single stray trade does not count: it must hold, and with another trade. */
    void confirm(long second, int afterSeconds, PairWindows seconds) {
        confirmed |= afterSeconds == 0 || second - since >= afterSeconds
                && seconds.trades(since + 1, second + 1) > 0;
    }

    boolean isConfirmed() {
        return confirmed;
    }

    long since() {
        return since;
    }

    double startPrice() {
        return startPrice;
    }
}

package com.itwillf.core.detect;

import com.itwillf.core.market.Bar;

/**
 * The last 6 minutes of one pair, second by second. Seconds are counted since 1970, and ranges do
 * not include their end. Volumes and trades are running sums, so that any range costs the same.
 * Not thread-safe.
 */
final class PairWindows {

    /** 6 minutes, and one second before them for the price and the sums at their start. */
    private static final int SECONDS = 6 * 60 + 2;
    private static final long NONE = Long.MIN_VALUE;

    /** The price of the first trade; 0 without one, NaN if the second is unknown. */
    private final float[] open = new float[SECONDS];
    /** The last price until the end of the second; NaN if something unknown came after it. */
    private final double[] close = new double[SECONDS];
    /** The last price of the second that traded before the one that {@code close} is from. */
    private final float[] before = new float[SECONDS];
    private final double[] volume = new double[SECONDS];
    private final double[] buyVolume = new double[SECONDS];
    private final int[] trades = new int[SECONDS];
    /** Nothing before this second is known. */
    private long first = NONE;
    private long last = NONE;
    /** The latest second that is unknown. Usually older than any range that is asked for. */
    private long lastUnknown = NONE;

    /**
     * Seconds that were left out are unknown. A second that is not newer than the last one changes
     * nothing: false.
     *
     * @param bar null if the second is unknown
     */
    boolean add(long second, Bar bar) {
        if (second <= last) {
            return false;
        }
        if (last == NONE || second - last >= SECONDS) {
            startAt(second);
        }
        while (last + 1 < second) {
            append(null);
        }
        append(bar);
        return true;
    }

    private void startAt(long second) {
        first = second;
        last = second - 1;
        lastUnknown = last;
        int slot = slot(last);
        open[slot] = Float.NaN;
        close[slot] = Double.NaN;
        before[slot] = Float.NaN;
        volume[slot] = 0;
        buyVolume[slot] = 0;
        trades[slot] = 0;
    }

    private void append(Bar bar) {
        int from = slot(last);
        int to = slot(++last);
        if (bar == null) {
            open[to] = Float.NaN;
            lastUnknown = last;
            bar = Bar.NONE;
        } else {
            open[to] = (float) bar.open();
        }
        close[to] = bar.close();
        volume[to] = volume[from] + bar.buyVolume() + bar.sellVolume();
        buyVolume[to] = buyVolume[from] + bar.buyVolume();
        trades[to] = trades[from] + bar.trades();
        carryPrice(from, to);
    }

    /** Takes over the price of the second before, unless this one has its own or is unknown. */
    private void carryPrice(int from, int to) {
        if (open[to] > 0) {
            before[to] = (float) close[from];
        } else if (open[to] == 0) {
            close[to] = close[from];
            before[to] = before[from];
        } else {
            close[to] = Double.NaN;
            before[to] = Float.NaN;
        }
    }

    /** This second turned out to be incomplete. */
    void unknown(long second) {
        if (last == NONE || second > last) {
            return;
        }
        lastUnknown = Math.max(lastUnknown, second);
        long oldest = oldest();
        long from = Math.max(second, oldest);
        if (second < oldest) {
            // When the price at the oldest second was made is not known any more.
            int slot = slot(oldest - 1);
            close[slot] = Double.NaN;
            before[slot] = Float.NaN;
        } else {
            int slot = slot(second);
            int previous = slot(second - 1);
            double lostVolume = volume[slot] - volume[previous];
            double lostBuys = buyVolume[slot] - buyVolume[previous];
            int lostTrades = trades[slot] - trades[previous];
            open[slot] = Float.NaN;
            for (long later = second; later <= last; later++) {
                volume[slot(later)] -= lostVolume;
                buyVolume[slot(later)] -= lostBuys;
                trades[slot(later)] -= lostTrades;
            }
        }
        for (long later = from; later <= last; later++) {
            carryPrice(slot(later - 1), slot(later));
        }
    }

    boolean isEmpty() {
        return last == NONE;
    }

    /** The newest second. */
    long last() {
        return last;
    }

    /** The first second that ranges can start at. */
    private long oldest() {
        return Math.max(first, last - SECONDS + 2);
    }

    boolean isKnown(long from, long end) {
        if (last == NONE || from < oldest() || end > last + 1) {
            return false;
        }
        if (lastUnknown >= from) {
            for (long second = from; second < end; second++) {
                if (Float.isNaN(open[slot(second)])) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Of a known range, as the next two. */
    double volume(long from, long end) {
        return volume[slot(end - 1)] - volume[slot(from - 1)];
    }

    double buyVolume(long from, long end) {
        return buyVolume[slot(end - 1)] - buyVolume[slot(from - 1)];
    }

    int trades(long from, long end) {
        return trades[slot(end - 1)] - trades[slot(from - 1)];
    }

    /** What is known of the volume from this second on, as far back as is kept. */
    double volumeSince(long from) {
        return last == NONE || from > last ? 0 : volume(Math.max(from, oldest()), last + 1);
    }

    /** At the end of this second; NaN if not known. */
    double price(long second) {
        return last == NONE || second > last || second < oldest() - 1
                ? Double.NaN : close[slot(second)];
    }

    /** Between the ends of a known range, as a fraction; NaN if it never traded. */
    double change(long from, long end) {
        return price(end - 1) / startPrice(from, end) - 1;
    }

    /**
     * The last price before a known range. If something unknown lies between that trade and the
     * range, the price of the first trade in it.
     */
    double startPrice(long from, long end) {
        double price = close[slot(from - 1)];
        return Double.isNaN(price) ? firstPrice(from, end) : price;
    }

    /**
     * What {@link #startPrice} would be without the trades of the second it is from. If a change is
     * far smaller from here, that price was a stray one.
     */
    double otherStartPrice(long from, long end) {
        int slot = slot(from - 1);
        if (Double.isNaN(close[slot])) {
            double price = firstPrice(firstTraded(from, end) + 1, end);
            return Double.isNaN(price) ? close[slot(end - 1)] : price;
        }
        return Float.isNaN(before[slot]) ? firstPrice(from, end) : before[slot];
    }

    private double firstPrice(long from, long end) {
        long second = firstTraded(from, end);
        return second < end ? open[slot(second)] : Double.NaN;
    }

    /** {@code end} if there is none. */
    private long firstTraded(long from, long end) {
        long second = from;
        while (second < end && !(open[slot(second)] > 0)) {
            second++;
        }
        return second;
    }

    private static int slot(long second) {
        return (int) Math.floorMod(second, (long) SECONDS);
    }
}

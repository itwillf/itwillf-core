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
    /** A power of two, because finding a slot is most of what is done here. */
    private static final int SLOTS = 512;
    private static final long NONE = Long.MIN_VALUE;

    /**
     * The numbers of a second are next to each other in {@link #numbers}, so that reading them
     * takes one access to memory instead of six. With thousands of pairs that is what takes time.
     */
    private static final int NUMBERS = 6;
    /** The price of the first trade; 0 without one, NaN if the second is unknown. */
    private static final int OPEN = 0;
    /** The last price until the end of the second; NaN if something unknown came after it. */
    private static final int CLOSE = 1;
    /** The last price of the second that traded before the one that {@code CLOSE} is from. */
    private static final int BEFORE = 2;
    private static final int VOLUME = 3;
    private static final int BUY_VOLUME = 4;
    private static final int TRADES = 5;

    private final double[] numbers = new double[SLOTS * NUMBERS];
    /** Nothing before this second is known. */
    private long first = NONE;
    private long last = NONE;
    /**
     * The newest second that is written. Those from there to {@code last} are known and had no
     * trades. As most pairs trade rarely, they are only written once somebody asks.
     */
    private long written = NONE;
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
        if (bar != null && bar.trades() == 0) {
            last = second;
        } else {
            append(bar);
        }
        return true;
    }

    /** Writes the quiet seconds. */
    private void write() {
        int from = slot(written);
        // Older ones are not kept.
        for (long second = Math.max(written + 1, last - SECONDS); second <= last; second++) {
            int to = slot(second);
            System.arraycopy(numbers, from, numbers, to, NUMBERS);
            numbers[to + OPEN] = 0;
            from = to;
        }
        written = last;
    }

    private void startAt(long second) {
        first = second;
        last = second - 1;
        written = last;
        lastUnknown = last;
        int slot = slot(last);
        numbers[slot + OPEN] = Double.NaN;
        numbers[slot + CLOSE] = Double.NaN;
        numbers[slot + BEFORE] = Double.NaN;
        numbers[slot + VOLUME] = 0;
        numbers[slot + BUY_VOLUME] = 0;
        numbers[slot + TRADES] = 0;
    }

    private void append(Bar bar) {
        write();
        int from = slot(last);
        int to = slot(++last);
        written = last;
        if (bar == null) {
            numbers[to + OPEN] = Double.NaN;
            lastUnknown = last;
            bar = Bar.NONE;
        } else {
            numbers[to + OPEN] = bar.open();
        }
        numbers[to + CLOSE] = bar.close();
        numbers[to + VOLUME] = numbers[from + VOLUME] + bar.buyVolume() + bar.sellVolume();
        numbers[to + BUY_VOLUME] = numbers[from + BUY_VOLUME] + bar.buyVolume();
        numbers[to + TRADES] = numbers[from + TRADES] + bar.trades();
        carryPrice(from, to);
    }

    /** Takes over the price of the second before, unless this one has its own or is unknown. */
    private void carryPrice(int from, int to) {
        if (numbers[to + OPEN] > 0) {
            numbers[to + BEFORE] = numbers[from + CLOSE];
        } else if (numbers[to + OPEN] == 0) {
            numbers[to + CLOSE] = numbers[from + CLOSE];
            numbers[to + BEFORE] = numbers[from + BEFORE];
        } else {
            numbers[to + CLOSE] = Double.NaN;
            numbers[to + BEFORE] = Double.NaN;
        }
    }

    /** This second turned out to be incomplete. */
    void unknown(long second) {
        if (last == NONE || second > last) {
            return;
        }
        write();
        lastUnknown = Math.max(lastUnknown, second);
        long oldest = oldest();
        long from = Math.max(second, oldest);
        if (second < oldest) {
            // When the price at the oldest second was made is not known any more.
            int slot = slot(oldest - 1);
            numbers[slot + CLOSE] = Double.NaN;
            numbers[slot + BEFORE] = Double.NaN;
        } else {
            int slot = slot(second);
            int previous = slot(second - 1);
            double lostVolume = numbers[slot + VOLUME] - numbers[previous + VOLUME];
            double lostBuys = numbers[slot + BUY_VOLUME] - numbers[previous + BUY_VOLUME];
            double lostTrades = numbers[slot + TRADES] - numbers[previous + TRADES];
            numbers[slot + OPEN] = Double.NaN;
            for (long later = second; later <= last; later++) {
                numbers[slot(later) + VOLUME] -= lostVolume;
                numbers[slot(later) + BUY_VOLUME] -= lostBuys;
                numbers[slot(later) + TRADES] -= lostTrades;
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
                if (Double.isNaN(at(second, OPEN))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Of a known range, as the next two. */
    double volume(long from, long end) {
        return at(end - 1, VOLUME) - at(from - 1, VOLUME);
    }

    double buyVolume(long from, long end) {
        return at(end - 1, BUY_VOLUME) - at(from - 1, BUY_VOLUME);
    }

    int trades(long from, long end) {
        return (int) (at(end - 1, TRADES) - at(from - 1, TRADES));
    }

    /** What is known of the volume from this second on, as far back as is kept. */
    double volumeSince(long from) {
        return last == NONE || from > last ? 0 : volume(Math.max(from, oldest()), last + 1);
    }

    /** At the end of this second; NaN if not known. */
    double price(long second) {
        return last == NONE || second > last || second < oldest() - 1
                ? Double.NaN : at(second, CLOSE);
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
        double price = at(from - 1, CLOSE);
        return Double.isNaN(price) ? firstPrice(from, end) : price;
    }

    /**
     * What {@link #startPrice} would be without the trades of the second it is from. If a change is
     * far smaller from here, that price was a stray one.
     */
    double otherStartPrice(long from, long end) {
        if (Double.isNaN(at(from - 1, CLOSE))) {
            double price = firstPrice(firstTraded(from, end) + 1, end);
            return Double.isNaN(price) ? at(end - 1, CLOSE) : price;
        }
        double before = at(from - 1, BEFORE);
        return Double.isNaN(before) ? firstPrice(from, end) : before;
    }

    private double firstPrice(long from, long end) {
        long second = firstTraded(from, end);
        return second < end ? at(second, OPEN) : Double.NaN;
    }

    /** {@code end} if there is none. */
    private long firstTraded(long from, long end) {
        long second = from;
        while (second < end && !(at(second, OPEN) > 0)) {
            second++;
        }
        return second;
    }

    private double at(long second, int number) {
        if (written < last) {
            write();
        }
        return numbers[slot(second) + number];
    }

    private static int slot(long second) {
        return ((int) second & (SLOTS - 1)) * NUMBERS;
    }
}

package com.itwillf.core.detect;

import java.util.Arrays;
import java.util.List;

/**
 * What the liquid coins do together: the median of their changes and volumes in each window, and
 * how far apart they are. Kept for a minute, so that a connection that runs behind is compared with
 * the market of its own time, which its own coins complete.
 */
final class Market {

    /**
     * How many seconds something that a pair is compared with may be behind it. Must be less than
     * the time a detection takes to be confirmed: if it lags by longer, a move of both looks like
     * one of the pair alone.
     */
    static final int MAX_BEHIND = 1;
    /** Fewer coins say nothing about the market. */
    private static final int MIN_COINS = 5;
    private static final int KEPT = 60;
    /** What turns a median deviation into the standard deviation of a normal distribution. */
    private static final double DEVIATION_FACTOR = 1.4826;

    private final int windows;
    private final Moment[] moments = new Moment[KEPT];
    private List<WatchedPair> crypto = List.of();
    private List<WatchedPair> stocks = List.of();
    private long newest = Long.MIN_VALUE;
    private double[] changes = new double[0];
    private double[] volumes = new double[0];

    Market(int windows) {
        this.windows = windows;
        Arrays.setAll(moments, i -> new Moment(windows));
    }

    /** One second. */
    static final class Moment {
        private long second = Long.MIN_VALUE;
        final Group crypto;
        final Group stocks;

        Moment(int windows) {
            crypto = new Group(windows);
            stocks = new Group(windows);
        }
    }

    /**
     * By window. All 0 if the group has fewer than 5 coins. NaN if it has more, but fewer than 5
     * of them are known at that second: then nobody can tell what the market did.
     */
    static final class Group {
        final double[] change;
        final double[] changeSpread;
        /** Of the deviations from each coin's own typical volume. */
        final double[] volume;
        final double[] volumeSpread;

        Group(int windows) {
            change = new double[windows];
            changeSpread = new double[windows];
            volume = new double[windows];
            volumeSpread = new double[windows];
        }
    }

    void coins(List<WatchedPair> newCrypto, List<WatchedPair> newStocks) {
        crypto = newCrypto;
        stocks = newStocks;
        int most = Math.max(crypto.size(), stocks.size());
        if (changes.length < most) {
            changes = new double[most];
            volumes = new double[most];
        }
    }

    /** Another connection has delivered this second. Counts what is known of it by now. */
    void closed(long second) {
        newest = Math.max(newest, second);
        if (second <= newest - KEPT) {
            return;
        }
        Moment moment = moments[slot(second)];
        moment.second = second;
        measure(crypto, moment.crypto, second);
        measure(stocks, moment.stocks, second);
    }

    /** Null if it is no longer kept. */
    Moment at(long second) {
        Moment moment = moments[slot(second)];
        return moment.second == second ? moment : null;
    }

    private void measure(List<WatchedPair> coins, Group group, long second) {
        double tooFew = coins.size() < MIN_COINS ? 0 : Double.NaN;
        for (int window = 0; window < windows; window++) {
            int changeCount = 0;
            int volumeCount = 0;
            for (WatchedPair coin : coins) {
                // A faster connection may be ahead of this second already.
                long latest = Math.min(second, coin.seconds.last());
                if (second - latest > MAX_BEHIND) {
                    continue;
                }
                double change = coin.change(window, latest);
                if (Double.isNaN(change)) {
                    continue;
                }
                changes[changeCount++] = change;
                double multiple = coin.multiple(window, latest);
                if (!Double.isNaN(multiple)) {
                    volumes[volumeCount++] = coin.volumeDeviation(window, multiple);
                }
            }
            group.change[window] = median(changes, changeCount, tooFew);
            group.changeSpread[window] = spread(changes, changeCount, group.change[window], tooFew);
            group.volume[window] = median(volumes, volumeCount, tooFew);
            group.volumeSpread[window] = spread(volumes, volumeCount, group.volume[window], tooFew);
        }
    }

    private static double median(double[] values, int count, double tooFew) {
        return count < MIN_COINS ? tooFew : medianOf(values, count);
    }

    /** Of the first {@code count} values, at least one. Sorts them. */
    static double medianOf(double[] values, int count) {
        Arrays.sort(values, 0, count);
        return (values[(count - 1) / 2] + values[count / 2]) / 2;
    }

    /** Overwrites the values. */
    private static double spread(double[] values, int count, double median, double tooFew) {
        for (int i = 0; i < count; i++) {
            values[i] = Math.abs(values[i] - median);
        }
        return DEVIATION_FACTOR * median(values, count, tooFew);
    }

    private static int slot(long second) {
        return (int) Math.floorMod(second, (long) KEPT);
    }
}

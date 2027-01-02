package com.itwillf.core.detect;

import com.itwillf.core.market.Median;
import java.util.Arrays;
import java.util.List;

/**
 * What the liquid coins do together: the median of their changes and volumes in each window, and
 * how far apart they are. It is that of the second that is being closed, so that a connection that
 * runs behind is compared with the market of its own time, which its own coins complete.
 *
 * <p>Looking at every liquid coin is much work, and most seconds have nothing to compare. So a
 * number is worked out when it is first asked for.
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
    /** How many seconds a connection may run behind the fastest one and still be compared. */
    private static final int KEPT = 60;
    /** What turns a median deviation into the standard deviation of a normal distribution. */
    private static final double DEVIATION_FACTOR = 1.4826;

    final Group crypto;
    final Group stocks;
    private long newest = Long.MIN_VALUE;
    /** The second that all numbers are of. */
    private long second = Long.MIN_VALUE;

    /** @param stocksFrom has the stocks to compare with if there are too few here; or null */
    Market(int windows, Market stocksFrom) {
        crypto = new Group(windows, null);
        stocks = new Group(windows, stocksFrom == null ? null : stocksFrom.stocks);
    }

    void coins(List<WatchedPair> newCrypto, List<WatchedPair> newStocks) {
        crypto.coins(newCrypto);
        stocks.coins(newStocks);
    }

    /**
     * Another connection has delivered this second. Until the next call, all numbers are of this
     * second and count what is known of it by now.
     *
     * @return false if it is too old
     */
    boolean closed(long newSecond) {
        newest = Math.max(newest, newSecond);
        second = newSecond;
        Arrays.fill(crypto.measured, false);
        Arrays.fill(stocks.measured, false);
        return newSecond > newest - KEPT;
    }

    /**
     * By window. All 0 if the group has fewer than 5 coins. NaN if it has more, but fewer than 5
     * of them are known at that second: then nobody can tell what the market did.
     *
     * <p>If it has fewer than 5 coins and there is a substitute, the numbers are those of the
     * substitute's coins, at the second of this market. They are NaN if fewer than 5 are known, also
     * if it has no more: the other exchange has many, so it is not ready yet.
     */
    final class Group {
        /** Of another exchange; or null. */
        private final Group substitute;
        private List<WatchedPair> coins = List.of();
        private final boolean[] measured;
        private final double[] change;
        private final double[] changeSpread;
        private final double[] volume;
        private final double[] volumeSpread;
        private double[] changes = new double[0];
        private double[] volumes = new double[0];

        Group(int windows, Group substitute) {
            this.substitute = substitute;
            measured = new boolean[windows];
            change = new double[windows];
            changeSpread = new double[windows];
            volume = new double[windows];
            volumeSpread = new double[windows];
        }

        private void coins(List<WatchedPair> newCoins) {
            coins = newCoins;
        }

        double change(int window) {
            measure(window);
            return change[window];
        }

        double changeSpread(int window) {
            measure(window);
            return changeSpread[window];
        }

        /** Of the deviations from each coin's own typical volume. */
        double volume(int window) {
            measure(window);
            return volume[window];
        }

        double volumeSpread(int window) {
            measure(window);
            return volumeSpread[window];
        }

        private void measure(int window) {
            if (measured[window]) {
                return;
            }
            measured[window] = true;
            boolean isSubstituted = coins.size() < MIN_COINS && substitute != null;
            List<WatchedPair> compared = isSubstituted ? substitute.coins : coins;
            double tooFew = coins.size() < MIN_COINS && !isSubstituted ? 0 : Double.NaN;
            if (changes.length < compared.size()) {
                changes = new double[compared.size()];
                volumes = new double[compared.size()];
            }
            int changeCount = 0;
            int volumeCount = 0;
            for (WatchedPair coin : compared) {
                // A faster connection, or the other exchange, may be ahead of this second already.
                long latest = Math.min(second, coin.seconds.last());
                if (second - latest > MAX_BEHIND) {
                    continue;
                }
                double coinChange = coin.change(window, latest);
                if (Double.isNaN(coinChange)) {
                    continue;
                }
                changes[changeCount++] = coinChange;
                double multiple = coin.multiple(window, latest);
                if (!Double.isNaN(multiple)) {
                    volumes[volumeCount++] = coin.volumeDeviation(window, multiple);
                }
            }
            change[window] = median(changes, changeCount, tooFew);
            changeSpread[window] = spread(changes, changeCount, change[window], tooFew);
            volume[window] = median(volumes, volumeCount, tooFew);
            volumeSpread[window] = spread(volumes, volumeCount, volume[window], tooFew);
        }
    }

    private static double median(double[] values, int count, double tooFew) {
        return count < MIN_COINS ? tooFew : Median.of(values, count);
    }

    /** Overwrites the values. */
    private static double spread(double[] values, int count, double median, double tooFew) {
        for (int i = 0; i < count; i++) {
            values[i] = Math.abs(values[i] - median);
        }
        return DEVIATION_FACTOR * median(values, count, tooFew);
    }
}

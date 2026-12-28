package com.itwillf.core.detect;

import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.util.Arrays;
import java.util.List;

/** Everything the detector keeps about one pair. Windows are numbered as in the settings. */
final class WatchedPair {

    static final int NOWHERE = -1;
    private static final long SECOND_MS = 1_000;
    private static final long MINUTE_MS = 60_000;
    private static final long HOUR_MS = 60 * MINUTE_MS;
    private static final long DAY_MS = 24 * HOUR_MS;
    /** How often the normals are worked out, also for a pair in its first day. */
    private static final long REFRESH_MS = 5 * MINUTE_MS;
    private static final long YOUNG_REFRESH_MS = MINUTE_MS;
    /** Below this share of the usual volume, less volume makes no difference. */
    private static final double LEAST_MULTIPLE = 0.1;

    final Instrument pair;
    final boolean dollarPair;
    final boolean leader;
    final Reference reference;
    final PairWindows seconds = new PairWindows();
    final Streak[] priceStreaks;
    final Streak[] volumeStreaks;

    /** The base, or the whole pair while its quote currency takes its rate from it. */
    String coin;
    /** Where the rate of its quote currency comes from. Null without one, as for dollars. */
    WatchedPair rateSource;
    /** The connection that delivered it last, or NOWHERE once that has dropped it. */
    int connection = NOWHERE;
    /** What it traded in the second that is being closed. */
    private Bar traded;
    private long tradedSecond;
    private boolean ready;
    /** Whether any streak may be running. Nearly always there is none, and nothing to end. */
    private boolean hasStreaks;
    /** Since it became ready, no second of it has come. */
    private boolean awaited;

    /**
     * Spreads the refreshes of all pairs over the seconds. From the symbol, so that the same input
     * gives the same detections in every run.
     */
    private final int turn;
    private final List<Window> windows;
    private final PairHistory history;
    private long listedAtMs = -1;
    /** The end of the first bar that is known to have traded. */
    private long firstTradedMs = Long.MAX_VALUE;
    /** In the quote currency; since the listing for a new one. */
    private double dayVolume;
    private long refreshAtMs;
    private long refreshedMs;
    /** Whether it is large enough to need them. */
    private boolean hasNormals;
    /** Whether a normal is still to be worked out, as of the last refresh. */
    private final boolean[] isDue;
    /** What is normal for a liquid coin, by window. Belongs to the survey, which changes it. */
    private final Normal[] typical;
    /** Null where too little is known. */
    private final Normal[] own;
    /** Only where there is no own normal. */
    private final double[] meanVolume;
    /** What counts as normal: its own, typical ones or a mix. Null if there is neither. */
    private final Normal[] normals;

    WatchedPair(Instrument pair, List<Window> windows, CoinTable coins, Normal[] typical) {
        this.pair = pair;
        turn = Math.floorMod(pair.symbol().hashCode(), (int) (REFRESH_MS / SECOND_MS));
        this.windows = windows;
        dollarPair = coins.dollars().contains(pair.quote());
        leader = coins.isLeader(pair.base());
        reference = coins.referenceOf(pair.base());
        coin = pair.base();
        history = new PairHistory(pair);
        this.typical = typical;
        isDue = new boolean[windows.size()];
        own = new Normal[windows.size()];
        normals = new Normal[windows.size()];
        meanVolume = new double[windows.size()];
        priceStreaks = streaks(windows.size());
        volumeStreaks = streaks(windows.size());
    }

    private static Streak[] streaks(int count) {
        Streak[] streaks = new Streak[count];
        Arrays.setAll(streaks, i -> new Streak());
        return streaks;
    }

    void setTraded(long second, Bar bar) {
        traded = bar;
        tradedSecond = second;
    }

    /** Null if it did not trade in this second. */
    Bar takeTraded(long second) {
        Bar bar = tradedSecond == second ? traded : null;
        traded = null;
        return bar;
    }

    /** False if this second is not newer than the last one. */
    boolean add(long second, Bar bar) {
        if (!seconds.add(second, bar)) {
            return false;
        }
        awaited = false;
        if (bar != null && bar.trades() > 0) {
            dayVolume += bar.buyVolume() + bar.sellVolume();
            firstTradedMs = Math.min(firstTradedMs, (second + 1) * SECOND_MS);
        }
        return true;
    }

    void add(BarChunk chunk) {
        history.add(chunk);
        long barMs = chunk.barSeconds() * SECOND_MS;
        long endMs = chunk.startMs() + barMs;
        int bars = chunk.barSeconds() == 60 ? 60 : 6;
        for (int i = 0; i < bars && endMs < firstTradedMs; i++, endMs += barMs) {
            Bar bar = chunk.bar(pair, i);
            if (bar != null && bar.trades() > 0) {
                firstTradedMs = endMs;
            }
        }
    }

    void unknown(long startMs) {
        seconds.unknown(Math.floorDiv(startMs, SECOND_MS));
        history.unknown(startMs);
    }

    /** @param newListedAtMs -1 if the pair is not new */
    void ready(long newListedAtMs) {
        ready = true;
        awaited = true;
        listedAtMs = newListedAtMs;
    }

    boolean isReady() {
        return ready;
    }

    /** False once its connection has dropped it. */
    boolean isWatched() {
        return connection != NOWHERE || awaited;
    }

    /** Whether its newest second is known and did not end before this. */
    boolean isKnownSince(long ms) {
        long last = seconds.last();
        return seconds.isKnown(last, last + 1) && (last + 1) * SECOND_MS >= ms;
    }

    /** Whether it was listed within the past 24 hours. */
    boolean isYoung(long nowMs) {
        return listedAtMs >= 0 && nowMs - listedAtMs < DAY_MS;
    }

    private boolean isInFirstHour(long nowMs) {
        return listedAtMs >= 0 && nowMs - listedAtMs < HOUR_MS;
    }

    long listedAtMs(long nowMs) {
        return isYoung(nowMs) ? listedAtMs : -1;
    }

    /** Whether nothing was heard of it for a day, since it was dropped. */
    boolean isForgotten(long nowMs) {
        long lastMs = seconds.isEmpty() ? 0 : seconds.last() * SECOND_MS;
        return connection == NOWHERE && !awaited
                && Math.max(lastMs, history.knownUntilMs()) < nowMs - DAY_MS;
    }

    double dayVolume() {
        return dayVolume;
    }

    // Normals

    boolean isRefreshDue(long nowMs) {
        return ready && nowMs >= refreshAtMs;
    }

    /** Whether {@link #refresh} found the pair too small, or was never called. */
    boolean lacksNormals() {
        return !hasNormals;
    }

    /**
     * Its own numbers have to be worked out again. That is most of the work of the detection, and
     * most of them are never looked at. So a normal is only worked out when it is asked for, as of
     * now.
     *
     * @param rate in dollars, of its quote currency. Without one, and below this volume in a day,
     *             the pair is not evaluated and has no normals
     */
    void refresh(long nowMs, double rate, double minDayVolumeUsd) {
        boolean young = isYoung(nowMs);
        long periodMs = young ? YOUNG_REFRESH_MS : REFRESH_MS;
        long turnMs = turn * SECOND_MS % periodMs;
        refreshAtMs = (Math.floorDiv(nowMs - turnMs, periodMs) + 1) * periodMs + turnMs;
        refreshedMs = nowMs;

        // The history runs behind by a minute or two.
        double known = history.volume24h(nowMs)
                + seconds.volumeSince(history.knownUntilMs() / SECOND_MS);
        // What was seen of a new pair stays seen, even if a minute of it is incomplete.
        dayVolume = young ? Math.max(dayVolume, known) : known;

        hasNormals = dayVolume * rate >= minDayVolumeUsd;
        Arrays.fill(isDue, hasNormals);
        Arrays.fill(own, null);
        Arrays.fill(normals, null);
    }

    private void workOut(int window) {
        isDue[window] = false;
        long fromMs = !isYoung(refreshedMs) ? 0
                : firstTradedMs == Long.MAX_VALUE ? listedAtMs : Math.max(listedAtMs, firstTradedMs);
        int length = windows.get(window).seconds();
        own[window] = history.normal(length, refreshedMs, fromMs);
        meanVolume[window] = own[window] == null
                ? history.meanVolume(length, refreshedMs, fromMs) : Double.NaN;
        blend(window, refreshedMs);
    }

    /** As far as is known: a normal that nobody asked for may turn out to be missing. */
    boolean needsTypical(long nowMs) {
        if (!hasNormals || isYoung(nowMs)) {
            return hasNormals;
        }
        for (int i = 0; i < own.length; i++) {
            if (own[i] == null && !isDue[i]) {
                return true;
            }
        }
        return false;
    }

    /** What is typical has changed. */
    void blend(long nowMs) {
        for (int i = 0; i < own.length; i++) {
            if (hasNormals && !isDue[i]) {
                blend(i, nowMs);
            }
        }
    }

    private void blend(int i, long nowMs) {
        boolean young = isYoung(nowMs);
        if (own[i] != null && (!young || typical[i] == null)) {
            normals[i] = own[i];
        } else if (typical[i] == null) {
            normals[i] = null;
        } else if (own[i] != null) {
            normals[i] = Normal.blend(typical[i], own[i], (double) (nowMs - listedAtMs) / HOUR_MS);
        } else if (!Double.isNaN(meanVolume[i]) || isInFirstHour(nowMs)) {
            normals[i] = new Normal(typical[i].priceSpread(), meanVolume[i],
                    typical[i].typicalLog(), typical[i].volumeSpread());
        } else {
            normals[i] = null;
        }
    }

    /** Its own, if it has a whole day of its own. Null otherwise. */
    Normal ownNormal(int window, long nowMs) {
        if (isYoung(nowMs)) {
            return null;
        }
        normal(window);
        return own[window];
    }

    Normal normal(int window) {
        if (isDue[window]) {
            workOut(window);
        }
        return normals[window];
    }

    // One window that ends with a second

    /**
     * Whether every second of it is known, and it does not begin before a new pair's first trade.
     */
    boolean isWhole(int window, long second) {
        long from = second + 1 - windows.get(window).seconds();
        return seconds.isKnown(from, second + 1)
                && (from * SECOND_MS >= firstTradedMs || !isYoung((second + 1) * SECOND_MS));
    }

    /** In the quote currency; NaN if the window is not whole or nothing ever traded. */
    double change(int window, long second) {
        return isWhole(window, second)
                ? seconds.change(second + 1 - windows.get(window).seconds(), second + 1)
                : Double.NaN;
    }

    /** Volume ÷ usual. NaN in the first hour, or if there is no usual volume. */
    double multiple(int window, long second) {
        Normal normal = normal(window);
        if (normal == null || !(normal.usualVolume() > 0)
                || isInFirstHour((second + 1) * SECOND_MS)) {
            return Double.NaN;
        }
        return seconds.volume(second + 1 - windows.get(window).seconds(), second + 1)
                / normal.usualVolume();
    }

    /** How far the volume is from the typical one, on a logarithmic scale. */
    double volumeDeviation(int window, double multiple) {
        return Math.log(Math.max(multiple, LEAST_MULTIPLE)) - normal(window).typicalLog();
    }

    /** To be called when one begins. */
    void streaksMayRun() {
        hasStreaks = true;
    }

    void endStreaks() {
        if (hasStreaks) {
            for (int i = 0; i < priceStreaks.length; i++) {
                endStreaks(i);
            }
            hasStreaks = false;
        }
    }

    void endStreaks(int window) {
        if (hasStreaks) {
            priceStreaks[window].end();
            volumeStreaks[window].end();
        }
    }
}

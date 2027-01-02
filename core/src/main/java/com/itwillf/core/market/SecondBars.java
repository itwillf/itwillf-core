package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Folds the trades of one exchange into one-second bars. Not thread-safe.
 *
 * <p>A second closes when its own connection delivers something late enough to prove that every
 * trade of that second has arrived. Whatever cannot be proven is unknown, never quiet.
 */
public final class SecondBars {

    private static final long SECOND_MS = 1_000;
    /** How long after its end a second stays open, on top of the feed delay. */
    private static final long GRACE_MS = 500;
    /**
     * A feed further behind counts as lost. Less than the 60 s for which a connection can still be
     * compared with the others.
     */
    private static final long MAX_DELAY_MS = 45_000;
    /** A trade dated further ahead of its arrival than this has no believable time. */
    public static final long MAX_AHEAD_MS = 10_000;
    private static final double MAX_LATE_SHARE = 0.01;
    /** How many delivered seconds can still be corrected. */
    private static final int CORRECTABLE_SECONDS = 600;

    private final String exchange;
    private final BarSink sink;
    private final Map<Integer, Connection> connections = new HashMap<>();
    private long lateTrades;

    public SecondBars(String exchange, BarSink sink) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.sink = requireNonNull(sink, "sink");
    }

    /**
     * Every trade of these pairs from {@code fromMs} on is delivered. Ends their open gap. For a
     * pair that is covered already, nothing changes.
     */
    public void covered(int connection, Set<Instrument> pairs, long fromMs) {
        connections.computeIfAbsent(connection, id -> new Connection(id, startOfSecond(fromMs)))
                .covered(pairs, fromMs);
    }

    public void dropped(int connection, Set<String> symbols) {
        Connection known = connections.get(connection);
        if (known != null) {
            known.dropped(symbols);
        }
    }

    public void trade(int connection, Trade trade, long receivedMs) {
        Connection known = connections.get(connection);
        if (known != null) {
            known.trade(trade, receivedMs);
        }
    }

    public void alive(int connection, long receivedMs) {
        Connection known = connections.get(connection);
        if (known != null) {
            known.alive(receivedMs);
        }
    }

    public void gap(int connection, Gap gap) {
        Connection known = connections.get(connection);
        if (known != null) {
            known.gap(gap);
        }
    }

    /** Closes seconds of connections that cover no pair. Call a few times a second. */
    public void advance(long nowMs) {
        for (Connection connection : connections.values()) {
            connection.advance(nowMs);
        }
    }

    /**
     * How far trades run behind the exchange's clock: the median of the past 10 s, rounded up to
     * 50 ms and at most a minute. Empty before the first trade.
     */
    public OptionalLong delayMs(int connection) {
        Connection known = connections.get(connection);
        return known == null || !known.delay.measured()
                ? OptionalLong.empty()
                : OptionalLong.of(known.delay.medianMs());
    }

    /** Trades that arrived after their second had closed, since start. */
    public long lateTrades() {
        return lateTrades;
    }

    /** How many stretches of missing time wait for their seconds to close. For tests. */
    int gapsHeld(int connection) {
        Connection known = connections.get(connection);
        return known == null ? 0 : known.pairs.values().stream().mapToInt(p -> p.gaps.size()).sum();
    }

    private static long startOfSecond(long ms) {
        return Math.floorDiv(ms, SECOND_MS) * SECOND_MS;
    }

    private final class Connection {
        private final int id;
        private final Map<String, Pair> pairs = new HashMap<>();
        /** Bars of seconds that are still open, by start. */
        private final Map<Long, Map<Pair, Bar>> open = new HashMap<>();
        private final FeedDelay delay = new FeedDelay();
        /** The instruments of {@code pairs}, shared by all seconds until they change. */
        private Set<Instrument> instruments = Set.of();
        private int coveredPairs;
        /** Start of the oldest second that is not closed. */
        private long nextMs;

        Connection(int id, long nextMs) {
            this.id = id;
            this.nextMs = nextMs;
        }

        void covered(Set<Instrument> added, long fromMs) {
            for (Instrument instrument : added) {
                Pair pair = pairs.get(instrument.symbol());
                if (pair == null) {
                    pair = new Pair(nextMs);
                    pairs.put(instrument.symbol(), pair);
                }
                pair.instrument = instrument;
                if (!pair.isCovered()) {
                    pair.coverFrom(fromMs);
                    coveredPairs++;
                }
            }
            instrumentsChanged();
        }

        void dropped(Set<String> symbols) {
            for (String symbol : symbols) {
                Pair pair = pairs.remove(symbol);
                if (pair != null && pair.isCovered()) {
                    coveredPairs--;
                }
            }
            instrumentsChanged();
        }

        private void instrumentsChanged() {
            Set<Instrument> now = new HashSet<>();
            for (Pair pair : pairs.values()) {
                now.add(pair.instrument);
            }
            if (!now.equals(instruments)) {
                instruments = Set.copyOf(now);
            }
        }

        void trade(Trade trade, long receivedMs) {
            Pair pair = pairs.get(trade.symbol());
            if (trade.timeMs() - receivedMs > MAX_AHEAD_MS) {
                if (pair != null) {
                    // The whole second, so that a burst of such trades is recorded once.
                    long startMs = startOfSecond(receivedMs);
                    missing(pair, startMs, startMs + SECOND_MS - 1);
                }
            } else {
                delay.add(receivedMs - trade.timeMs(), receivedMs);
                if (pair != null) {
                    fold(pair, trade);
                }
            }
            alive(receivedMs);
        }

        private void fold(Pair pair, Trade trade) {
            long startMs = startOfSecond(trade.timeMs());
            if (startMs >= nextMs) {
                open.computeIfAbsent(startMs, start -> new HashMap<>())
                        .merge(pair, Bar.of(trade), Bar::then);
            } else if (startMs >= pair.firstMs) {
                lateTrades++;
                if (startMs >= oldestCorrectableMs()
                        && pair.addLate(startMs, trade.price() * trade.quantity())) {
                    correct(pair, startMs);
                }
            }
        }

        void alive(long receivedMs) {
            delay.expire(receivedMs);
            closeUntil(receivedMs - GRACE_MS - delay.safeMs());
        }

        void advance(long nowMs) {
            if (coveredPairs == 0) {
                closeUntil(nowMs - GRACE_MS);
            }
        }

        void gap(Gap gap) {
            boolean wasCovered = coveredPairs > 0;
            // An open gap starts when the last message arrived. On a feed that runs behind,
            // trades made up to the delay before that were still on their way.
            long openFromMs = gap.toMs() == Gap.OPEN ? gap.fromMs() - delay.highestMs() : 0;
            for (String symbol : gap.symbols()) {
                Pair pair = pairs.get(symbol);
                if (pair == null) {
                    continue;
                }
                if (gap.toMs() == Gap.OPEN) {
                    if (pair.isCovered()) {
                        coveredPairs--;
                    }
                    pair.openGapFrom(openFromMs);
                    correctDelivered(pair, openFromMs, Gap.OPEN);
                } else {
                    missing(pair, gap.fromMs(), Math.max(gap.fromMs(), gap.toMs()));
                }
            }
            if (wasCovered && coveredPairs == 0) {
                // The connection is lost, and with it trades of the open seconds that were still
                // on their way. Its successor cannot vouch for them.
                for (Pair pair : pairs.values()) {
                    pair.openGapFrom(nextMs);
                }
            }
        }

        /** Trades of {@code pair} may be missing from fromMs to toMs, both included. */
        private void missing(Pair pair, long fromMs, long toMs) {
            if (toMs >= nextMs) {
                pair.addGap(new Span(fromMs, toMs));
            }
            correctDelivered(pair, fromMs, toMs);
        }

        private void correctDelivered(Pair pair, long fromMs, long toMs) {
            long startMs = Math.max(startOfSecond(fromMs), oldestCorrectableMs());
            for (; startMs < nextMs && startMs <= toMs; startMs += SECOND_MS) {
                if (pair.isKnown(startMs)) {
                    correct(pair, startMs);
                }
            }
        }

        private void correct(Pair pair, long startMs) {
            pair.delivered(startMs, Pair.UNKNOWN);
            sink.unknown(pair.instrument, startMs);
        }

        private long oldestCorrectableMs() {
            return nextMs - CORRECTABLE_SECONDS * SECOND_MS;
        }

        /** Closes every second that ends at or before {@code endMs}. */
        private void closeUntil(long endMs) {
            while (nextMs + SECOND_MS <= endMs) {
                close();
            }
        }

        private void close() {
            long startMs = nextMs;
            Map<Pair, Bar> bars = open.remove(startMs);
            boolean allUnknown = coveredPairs == 0 || delay.medianMs() > MAX_DELAY_MS;
            Map<Instrument, Bar> traded = new HashMap<>();
            Set<Instrument> unknown = new HashSet<>();
            for (Pair pair : pairs.values()) {
                Bar bar = bars == null ? null : bars.get(pair);
                if (pair.closeGaps(startMs) || allUnknown) {
                    unknown.add(pair.instrument);
                    pair.delivered(startMs, Pair.UNKNOWN);
                } else if (bar == null) {
                    pair.delivered(startMs, 0.0);
                } else {
                    traded.put(pair.instrument, bar);
                    pair.delivered(startMs, bar.buyVolume() + bar.sellVolume());
                }
            }
            nextMs += SECOND_MS;
            sink.closed(new ClosedSecond(exchange, id, startMs, instruments, traded,
                    unknown.size() == instruments.size() ? instruments : unknown));
        }
    }

    /** A stretch of time, both ends included. */
    private record Span(long fromMs, long toMs) {

        boolean touches(long startMs) {
            return fromMs < startMs + SECOND_MS && toMs >= startMs;
        }

        boolean covers(Span other) {
            return fromMs <= other.fromMs && toMs >= other.toMs;
        }
    }

    /** One pair on one connection. */
    private static final class Pair {
        /** Stands in for the volume of a second that was delivered as unknown, or not at all. */
        static final double UNKNOWN = Double.NaN;

        /** The first second that can include this pair. */
        final long firstMs;
        /** Gaps that touch seconds not closed yet. */
        final List<Span> gaps = new ArrayList<>(1);
        Instrument instrument;
        /** Start of the open gap, or {@link Gap#OPEN} while the pair is covered. */
        private long openGapFromMs = Long.MIN_VALUE;
        /** Volume of each delivered second that can still be corrected, by second. */
        private final double[] volume = new double[CORRECTABLE_SECONDS];
        /** Volume that came after the close, by second. Most pairs never need it. */
        private double[] lateVolume;

        Pair(long firstMs) {
            this.firstMs = firstMs;
            Arrays.fill(volume, UNKNOWN);
        }

        boolean isCovered() {
            return openGapFromMs == Gap.OPEN;
        }

        void coverFrom(long fromMs) {
            gaps.add(new Span(openGapFromMs, Math.max(openGapFromMs, fromMs - 1)));
            openGapFromMs = Gap.OPEN;
        }

        void addGap(Span gap) {
            if (gaps.isEmpty() || !gaps.getLast().covers(gap)) {
                gaps.add(gap);
            }
        }

        void openGapFrom(long fromMs) {
            openGapFromMs = Math.min(openGapFromMs, fromMs);
        }

        /** Whether a gap touches this second. Forgets the gaps that end in it. */
        boolean closeGaps(long startMs) {
            boolean touched = openGapFromMs < startMs + SECOND_MS;
            if (!gaps.isEmpty()) {
                for (Span gap : gaps) {
                    touched |= gap.touches(startMs);
                }
                gaps.removeIf(gap -> gap.toMs() < startMs + SECOND_MS);
            }
            return touched;
        }

        void delivered(long startMs, double total) {
            int slot = slot(startMs);
            volume[slot] = total;
            if (lateVolume != null) {
                lateVolume[slot] = 0.0;
            }
        }

        boolean isKnown(long startMs) {
            return !Double.isNaN(volume[slot(startMs)]);
        }

        /** Returns true if so much came late that a second delivered as known is not. */
        boolean addLate(long startMs, double late) {
            if (!isKnown(startMs)) {
                return false;
            }
            if (lateVolume == null) {
                lateVolume = new double[CORRECTABLE_SECONDS];
            }
            int slot = slot(startMs);
            lateVolume[slot] += late;
            return lateVolume[slot] > MAX_LATE_SHARE * (volume[slot] + lateVolume[slot]);
        }

        private static int slot(long startMs) {
            return (int) Math.floorMod(startMs / SECOND_MS, (long) CORRECTABLE_SECONDS);
        }
    }

    /**
     * The delay of the trades received in the past 10 s: their median, kept up to date per trade,
     * and the highest of the latest ones.
     */
    private static final class FeedDelay {
        private static final long WINDOW_MS = 10_000;
        private static final int BUCKET_MS = 50;
        private static final long SLOT_MS = 500;
        /** The last bucket takes everything from a minute up. */
        private static final int BUCKETS = 60_000 / BUCKET_MS + 1;

        private final int[] counts = new int[BUCKETS];
        /** The trades in the window, oldest at {@code head}, in two rings of the same size. */
        private long[] receivedMs = new long[1_024];
        private short[] buckets = new short[1_024];
        private int head;
        private int size;
        private int median;
        /** Trades in buckets before {@code median}. */
        private int below;
        private boolean measured;
        /** The half second in which the last trade was received. */
        private long latestSlot = Long.MIN_VALUE;
        private int highestInSlot;
        private int highestInSlotBefore;

        boolean measured() {
            return measured;
        }

        long medianMs() {
            return (long) median * BUCKET_MS;
        }

        /**
         * How far behind the next trades may be. The median tells too late that a feed falls
         * behind. So it is at least the highest delay in the last half second with trades and in
         * the one before. Messages without a trade do not change that, because they can overtake
         * trades that are held up at the exchange.
         */
        long safeMs() {
            return (long) Math.max(median, Math.max(highestInSlot, highestInSlotBefore)) * BUCKET_MS;
        }

        /** The highest delay of the trades in the window, rounded like the median. 0 if none. */
        long highestMs() {
            for (int index = BUCKETS - 1; index > 0; index--) {
                if (counts[index] > 0) {
                    return (long) index * BUCKET_MS;
                }
            }
            return 0;
        }

        void add(long delayMs, long nowMs) {
            expire(nowMs);
            if (size == receivedMs.length) {
                grow();
            }
            // Rounded up, so that no second closes before the full delay has passed.
            long bucket = Math.ceilDiv(Math.max(0, delayMs), BUCKET_MS);
            int index = (int) Math.min(bucket, BUCKETS - 1);
            int tail = (head + size) & (receivedMs.length - 1);
            receivedMs[tail] = nowMs;
            buckets[tail] = (short) index;
            size++;
            counts[index]++;
            if (index < median) {
                below++;
            }
            measured = true;
            findMedian();
            long slot = Math.floorDiv(nowMs, SLOT_MS);
            if (slot != latestSlot) {
                highestInSlotBefore = slot == latestSlot + 1 ? highestInSlot : 0;
                highestInSlot = 0;
                latestSlot = slot;
            }
            highestInSlot = Math.max(highestInSlot, index);
        }

        /** Forgets trades older than the window. If none is left, the last median stays. */
        void expire(long nowMs) {
            boolean changed = false;
            // A trade from after now means that the clock was set back.
            while (size > 0 && (receivedMs[head] <= nowMs - WINDOW_MS || receivedMs[head] > nowMs)) {
                int index = buckets[head];
                counts[index]--;
                if (index < median) {
                    below--;
                }
                head = (head + 1) & (receivedMs.length - 1);
                size--;
                changed = true;
            }
            if (changed) {
                findMedian();
            }
        }

        /** Moves on from the last median, which is rarely more than a bucket away. */
        private void findMedian() {
            if (size == 0) {
                return;
            }
            int rank = size / 2;
            while (below > rank) {
                median--;
                below -= counts[median];
            }
            while (below + counts[median] <= rank) {
                below += counts[median];
                median++;
            }
        }

        private void grow() {
            int length = receivedMs.length;
            long[] moreReceived = new long[length * 2];
            short[] moreBuckets = new short[length * 2];
            for (int i = 0; i < length; i++) {
                int from = (head + i) & (length - 1);
                moreReceived[i] = receivedMs[from];
                moreBuckets[i] = buckets[from];
            }
            receivedMs = moreReceived;
            buckets = moreBuckets;
            head = 0;
        }
    }
}

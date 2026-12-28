package com.itwillf.core.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.util.Arrays;

/**
 * The past day of one pair in bars of 10 s and of a minute, and what is normal in it. About 80 KB.
 * Not thread-safe.
 *
 * <p>Known bars replace unknown ones. Where two blocks disagree about a bar, the one with more
 * volume wins, so that their order makes no difference.
 */
final class PairHistory {

    private static final int TEN_MS = 10_000;
    private static final int MINUTE_MS = 60_000;
    private static final int TENS_PER_MINUTE = 6;
    private static final long DAY_MS = 24 * 60 * MINUTE_MS;
    /** Left out at the end, so that a move does not become its own normal. */
    private static final long RECENT_MS = 15 * MINUTE_MS;
    /**
     * 24 h 15 min, and a little more to find the last price before that, also when a normal is only
     * asked for minutes after its time.
     */
    private static final int KEPT_MINUTES = 24 * 60 + 30;
    /** 20 of 24 hours. With fewer bars of 10 s, short windows are judged by the minutes. */
    private static final int MIN_KNOWN_TENS = 20 * 60 * TENS_PER_MINUTE;
    private static final int MIN_WINDOWS = 60;

    /** What turns these into the standard deviation of a normal distribution. */
    private static final double MEDIAN_OF_NORMAL = 0.6745;
    private static final double P95_OF_NORMAL = 1.96;
    private static final double DEVIATION_FACTOR = 1.4826;

    /** Used again each time, since this is called often and new memory is slow. */
    private static final ThreadLocal<Windows> WINDOWS = ThreadLocal.withInitial(Windows::new);

    private final Instrument pair;
    private final Bars tens = new Bars(TEN_MS, KEPT_MINUTES * TENS_PER_MINUTE);
    private final Bars minutes = new Bars(MINUTE_MS, KEPT_MINUTES);

    PairHistory(Instrument pair) {
        this.pair = requireNonNull(pair, "pair");
    }

    /** A block of 10 s or 60 s bars, in any order. Adding one again changes nothing. */
    void add(BarChunk chunk) {
        if (chunk.barSeconds() == 60) {
            long first = chunk.startMs() / MINUTE_MS;
            for (int i = 0; i < 60; i++) {
                put(minutes, first + i, chunk.bar(pair, i));
            }
        } else {
            long first = chunk.startMs() / TEN_MS;
            for (int i = 0; i < TENS_PER_MINUTE; i++) {
                put(tens, first + i, chunk.bar(pair, i));
            }
            fillMinute(chunk.startMs() / MINUTE_MS);
        }
    }

    private static void put(Bars bars, long index, Bar bar) {
        if (bar != null) {
            bars.put(index, (float) bar.close(), (float) (bar.buyVolume() + bar.sellVolume()));
        }
    }

    /** From its bars of 10 s, once all six are known. */
    private void fillMinute(long minute) {
        float price = 0;
        double volume = 0;
        for (int i = 0; i < TENS_PER_MINUTE; i++) {
            long index = minute * TENS_PER_MINUTE + i;
            if (!tens.isKnown(index)) {
                return;
            }
            int slot = tens.slot(index);
            volume += tens.volume[slot];
            if (tens.price[slot] > 0) {
                price = tens.price[slot];
            }
        }
        minutes.put(minute, price, (float) volume);
    }

    /** This second turned out to be incomplete. Its bars are unknown until they are added again. */
    void unknown(long secondMs) {
        tens.forget(Math.floorDiv(secondMs, TEN_MS));
        minutes.forget(Math.floorDiv(secondMs, MINUTE_MS));
    }

    /** How many of the whole minutes between these times are known. */
    int knownMinutes(long fromMs, long toMs) {
        return minutes.known(fromMs, toMs);
    }

    /**
     * In the quote currency, over the known minutes of the past 24 hours. Adds them all up, so do
     * not call it every second for every pair.
     */
    double volume24h(long nowMs) {
        long from = minutes.start(nowMs - DAY_MS);
        long to = minutes.end(nowMs);
        double sum = 0;
        int slot = minutes.slot(from);
        for (long index = from; index < to; index++) {
            float volume = minutes.volume[slot];
            sum += volume > 0 ? volume : 0;
            slot = slot + 1 == minutes.size ? 0 : slot + 1;
        }
        return sum;
    }

    /** The end of the newest minute that was known. 0 if there is none. */
    long knownUntilMs() {
        return minutes.end * MINUTE_MS;
    }

    /**
     * The mean volume of windows of this length over the known minutes of the time that
     * {@link #normal} looks at, however few they are. NaN without any.
     */
    double meanVolume(int windowSeconds, long nowMs, long firstTradeMs) {
        boolean isYoung = firstTradeMs > nowMs - DAY_MS;
        long to = minutes.end(nowMs - (isYoung ? windowSeconds * 1_000L : RECENT_MS));
        double sum = 0;
        int known = 0;
        for (long index = minutes.start(Math.max(nowMs - DAY_MS - RECENT_MS, firstTradeMs));
                index < to; index++) {
            float volume = minutes.volume[minutes.slot(index)];
            if (!Float.isNaN(volume)) {
                sum += volume;
                known++;
            }
        }
        return sum / known * windowSeconds / 60;
    }

    /**
     * What is normal in windows of this length. Null if fewer than 60 of them are known.
     *
     * @param firstTradeMs when the pair began to trade; only matters within 24 hours
     */
    Normal normal(int windowSeconds, long nowMs, long firstTradeMs) {
        int windowMs = windowSeconds * 1_000;
        boolean isShort = windowMs < MINUTE_MS;
        if (windowMs <= 0 || windowMs % (isShort ? TEN_MS : MINUTE_MS) != 0) {
            throw new IllegalArgumentException("a window of " + windowSeconds + " s");
        }
        boolean isYoung = firstTradeMs > nowMs - DAY_MS;
        long fromMs = Math.max(nowMs - DAY_MS - RECENT_MS, firstTradeMs);
        long toMs = nowMs - (isYoung ? windowMs : RECENT_MS);
        if (isShort && tens.known(fromMs, toMs) < MIN_KNOWN_TENS) {
            Normal minute = normal(60, nowMs, firstTradeMs);
            return minute == null ? null : ofPartOfAMinute(minute, windowSeconds / 60.0);
        }
        return normal(isShort ? tens : minutes, windowMs, fromMs, toMs);
    }

    /** As if prices were a random walk. */
    private static Normal ofPartOfAMinute(Normal minute, double part) {
        return new Normal(minute.priceSpread() * Math.sqrt(part), minute.usualVolume() * part,
                minute.typicalLog(), minute.volumeSpread());
    }

    private static Normal normal(Bars bars, int windowMs, long fromMs, long toMs) {
        int length = windowMs / bars.barMs;
        // Windows start at multiples of their length, so that a later look finds the same ones.
        long from = Math.ceilDiv(bars.start(fromMs), length) * length;
        int count = (int) Math.max(0, (bars.end(toMs) - from) / length);
        Windows windows = WINDOWS.get();
        windows.clear(count);
        float before = bars.lastPriceBefore(from);
        if (before > 0 && bars.known(from, count * length) == count * length) {
            windows.addKnown(bars, from, count, length, before);
        } else {
            windows.add(bars, from, count, length, before);
        }
        return windows.normal();
    }

    /** Collects what windows in a row traded and by how much their prices changed. */
    private static final class Windows {
        private final Histogram changes = new Histogram(Histogram.CHANGES);
        private final Histogram multiples = new Histogram(Histogram.MULTIPLES);
        /** Of the windows that traded, or of any others. */
        private double[] volumes = new double[0];
        /** The price before the first of them, and the last one of each. */
        private float[] prices = new float[1];
        private int size;
        /** The known windows without trades that are not in {@code volumes}. */
        private int quiet;

        /** Makes room for this many windows. */
        void clear(int most) {
            if (volumes.length < most) {
                volumes = new double[most];
                prices = new float[most + 1];
            }
            size = 0;
            quiet = 0;
            changes.clear();
            multiples.clear();
        }

        void add(Bars bars, long from, int count, int length, float priceBefore) {
            float before = priceBefore;
            int slot = bars.slot(from);
            for (int window = 0; window < count; window++) {
                float first = 0;
                int firstBar = 0;
                int lastBar = 0;
                float last = before;
                double volume = 0;
                for (int bar = 0; bar < length; bar++) {
                    float price = bars.price[slot];
                    float traded = bars.volume[slot];
                    slot = slot + 1 == bars.size ? 0 : slot + 1;
                    volume += traded;
                    if (price > 0) {
                        if (first == 0) {
                            first = price;
                            firstBar = bar;
                        }
                        last = price;
                        lastBar = bar;
                    } else if (Float.isNaN(traded)) {
                        last = 0;
                    }
                }
                if (!Double.isNaN(volume)) {
                    volumes[size++] = volume;
                    if (first == 0) {
                        changes.add(0);
                    } else if (before > 0) {
                        changes.add(Math.abs((double) last / before - 1));
                    } else if (lastBar > firstBar) {
                        // Something unknown lies before the window. Its first trade is not kept, but
                        // the last one of its first bar is close. Within one bar nothing can be told.
                        changes.add(Math.abs((double) last / first - 1));
                    }
                }
                before = last;
            }
        }

        /**
         * The same where every bar and the price before are known, as usual, but faster.
         * It has no branch on whether a bar traded: that is as good as random, and a processor that
         * guesses wrong loses more time than all the rest takes. The normals are most of the work of
         * the detection.
         */
        void addKnown(Bars bars, long from, int count, int length, float priceBefore) {
            prices[0] = priceBefore;
            int price = Float.floatToRawIntBits(priceBefore);
            int slot = bars.slot(from);
            for (int window = 0; window < count; window++) {
                int traded = 0;
                double volume = 0;
                for (int bar = 0; bar < length; bar++) {
                    int next = Float.floatToRawIntBits(bars.price[slot]);
                    // All ones if there is a price, and otherwise 0.
                    int isPrice = -next >> 31;
                    price = next & isPrice | price & ~isPrice;
                    traded |= isPrice;
                    volume += bars.volume[slot];
                    slot = slot + 1 == bars.size ? 0 : slot + 1;
                }
                // The next window overwrites these if this one did not trade.
                volumes[size] = volume;
                prices[size + 1] = Float.intBitsToFloat(price);
                size -= traded;
            }
            for (int i = 0; i < size; i++) {
                changes.add(Math.abs((double) prices[i + 1] / prices[i] - 1));
            }
            quiet = count - size;
            changes.add(0, quiet);
        }

        /** Null if too few windows are known. */
        Normal normal() {
            int known = size + quiet;
            if (known < MIN_WINDOWS) {
                return null;
            }
            double total = 0;
            for (int i = 0; i < size; i++) {
                total += volumes[i];
            }
            double priceSpread = Math.max(changes.quantile(0.5) / MEDIAN_OF_NORMAL,
                    changes.quantile(0.95) / P95_OF_NORMAL);
            double usual = total / known;
            double scale = usual > 0 ? 1 / usual : 0;
            for (int i = 0; i < size; i++) {
                multiples.add((float) volumes[i] * scale);
            }
            multiples.add(0, quiet);
            double typicalLog = Math.log(multiples.quantile(0.5));
            return new Normal(priceSpread, usual, typicalLog,
                    DEVIATION_FACTOR * multiples.medianLogDeviation(typicalLog));
        }
    }

    /** The latest bars of one length, in a ring. A bar's index is its start ÷ its length. */
    private static final class Bars {
        final int barMs;
        final int size;
        /** Of the last trade; 0 without one, or if the bar is unknown. */
        final float[] price;
        /** NaN if the bar is unknown. */
        final float[] volume;
        /** The index after the newest bar. */
        private long end;
        /** Every bar after this one is known, and maybe this one by now. */
        private long lastUnknown = Long.MIN_VALUE;

        Bars(int barMs, int size) {
            this.barMs = barMs;
            this.size = size;
            price = new float[size];
            volume = new float[size];
            Arrays.fill(volume, Float.NaN);
        }

        int slot(long index) {
            return (int) Math.floorMod(index, (long) size);
        }

        /** The first whole bar from this time on that is kept. */
        long start(long ms) {
            return Math.max(Math.ceilDiv(ms, barMs), end - size);
        }

        /** The index after the last whole bar until this time that is kept. */
        long end(long ms) {
            return Math.min(Math.floorDiv(ms, barMs), end);
        }

        boolean isKnown(long index) {
            return index >= end - size && index < end && !Float.isNaN(volume[slot(index)]);
        }

        int known(long fromMs, long toMs) {
            long from = start(fromMs);
            return known(from, (int) Math.max(0, end(toMs) - from));
        }

        /** Of this many kept bars from this index on. */
        private int known(long from, int count) {
            if (from > lastUnknown) {
                return count;
            }
            int first = slot(from);
            int beforeWrap = Math.min(count, size - first);
            return knownSlots(first, first + beforeWrap) + knownSlots(0, count - beforeWrap);
        }

        private int knownSlots(int fromSlot, int toSlot) {
            int known = 0;
            for (int slot = fromSlot; slot < toSlot; slot++) {
                known += Float.isNaN(volume[slot]) ? 0 : 1;
            }
            return known;
        }

        void put(long index, float newPrice, float newVolume) {
            if (index < end - size) {
                return;
            }
            if (index >= end) {
                for (long skipped = Math.max(end, index + 1 - size); skipped <= index; skipped++) {
                    clear(slot(skipped));
                }
                if (index > end) {
                    lastUnknown = index - 1;
                }
                end = index + 1;
            }
            int slot = slot(index);
            float oldVolume = volume[slot];
            if (Float.isNaN(oldVolume) || newVolume > oldVolume
                    || newVolume == oldVolume && newPrice > price[slot]) {
                price[slot] = newPrice;
                volume[slot] = newVolume;
            }
        }

        void forget(long index) {
            if (isKnown(index)) {
                clear(slot(index));
                lastUnknown = Math.max(lastUnknown, index);
            }
        }

        private void clear(int slot) {
            price[slot] = 0;
            volume[slot] = Float.NaN;
        }

        /** 0 if none is kept, or if something unknown lies between. */
        float lastPriceBefore(long index) {
            for (long earlier = index - 1; isKnown(earlier); earlier--) {
                if (price[slot(earlier)] > 0) {
                    return price[slot(earlier)];
                }
            }
            return 0;
        }
    }

    /**
     * Counts values in buckets that are at most 1.6% wide, found from the bits of the number
     * instead of its logarithm.
     */
    private static final class Histogram {
        /** How many of the 52 fraction bits of a double do not matter: 64 buckets a doubling. */
        private static final int SHIFT = 46;
        /** Enough for 24 doublings. */
        private static final int BUCKETS = 24 * 64;

        /** Values up to 0.000001 count as 0. */
        static final Scale CHANGES = new Scale(0x1p-20, 0);
        /** Values up to 0.1 count as 0.1. */
        static final Scale MULTIPLES = new Scale(0x1p-4, 0.1);

        private final Scale scale;
        private final int[] counts = new int[BUCKETS];

        Histogram(Scale scale) {
            this.scale = scale;
        }

        void clear() {
            Arrays.fill(counts, 0);
        }

        /** @param value not negative */
        void add(double value) {
            add(value, 1);
        }

        void add(double value, int times) {
            counts[scale.bucket(value)] += times;
        }

        private int size() {
            int size = 0;
            for (int count : counts) {
                size += count;
            }
            return size;
        }

        /** Interpolated within its bucket. */
        double quantile(double share) {
            double rank = share * size();
            int below = 0;
            int bucket = 0;
            while (bucket < BUCKETS - 1 && below + counts[bucket] < rank) {
                below += counts[bucket++];
            }
            if (bucket == 0) {
                return scale.floor;
            }
            double low = scale.lowEnd(bucket);
            double part = (rank - below) / Math.max(1, counts[bucket]);
            return Math.max(scale.floor, low + part * (scale.lowEnd(bucket + 1) - low));
        }

        /** The median distance of the values' logarithms from {@code center}. */
        double medianLogDeviation(double center) {
            double[] logs = scale.logs;
            int above = 0;
            while (above < BUCKETS && logs[above] < center) {
                above++;
            }
            int below = above - 1;
            int size = size();
            double distance = 0;
            int within = 0;
            // Takes in the nearest bucket on either side until half of the values are in.
            while (2 * within < size) {
                double down = below < 0 ? Double.POSITIVE_INFINITY : center - logs[below];
                double up = above == BUCKETS ? Double.POSITIVE_INFINITY : logs[above] - center;
                if (up <= down) {
                    distance = up;
                    within += counts[above++];
                } else {
                    distance = down;
                    within += counts[below--];
                }
            }
            return distance;
        }

        /** The buckets from {@code min} up. The first one holds everything up to {@code floor}. */
        private static final class Scale {
            final double floor;
            /** The upper bits of {@code min}. */
            private final int offset;
            private final long floorBits;
            /** The logarithm of the middle of each bucket. */
            final double[] logs = new double[BUCKETS];

            Scale(double min, double floor) {
                this.floor = floor;
                floorBits = Double.doubleToRawLongBits(floor);
                offset = (int) (Double.doubleToRawLongBits(min) >>> SHIFT);
                logs[0] = Math.log(floor);
                for (int bucket = 1; bucket < BUCKETS; bucket++) {
                    logs[bucket] = Math.max(logs[0],
                            Math.log((lowEnd(bucket) + lowEnd(bucket + 1)) / 2));
                }
            }

            /** Without a branch, too. The bits of positive numbers have the same order as they. */
            int bucket(double value) {
                long bits = Double.doubleToRawLongBits(value);
                int isAboveFloor = (int) (floorBits - bits >> 63);
                int bucket = Math.min((int) (bits >>> SHIFT) - offset, BUCKETS - 1);
                return Math.max(bucket, 0) & isAboveFloor;
            }

            double lowEnd(int bucket) {
                return Double.longBitsToDouble((long) (bucket + offset) << SHIFT);
            }
        }
    }
}

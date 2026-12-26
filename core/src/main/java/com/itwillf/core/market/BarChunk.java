package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The bars of all pairs of one exchange for one period. Immutable. Holds 6 bars of 10 s from the
 * start of a minute, or 60 bars of 60 s from the start of an hour.
 */
public final class BarChunk {

    private static final int MINUTE_MS = 60_000;
    private static final int HOUR_MS = 3_600_000;
    /** Trades first. The rest only makes sure that two different bars are never equal. */
    private static final Comparator<Bar> MOST_COMPLETE = Comparator.comparingInt(Bar::trades)
            .thenComparingDouble(Bar::buyVolume)
            .thenComparingDouble(Bar::sellVolume)
            .thenComparingDouble(Bar::open)
            .thenComparingDouble(Bar::high)
            .thenComparingDouble(Bar::low)
            .thenComparingDouble(Bar::close);

    private final String exchange;
    private final int barSeconds;
    private final long startMs;
    private final Map<Instrument, Bar[]> bars;

    /** In {@code bars}, null is an unknown bar and {@link Bar#NONE} one without trades. */
    public BarChunk(String exchange, int barSeconds, long startMs, Map<Instrument, Bar[]> bars) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.barSeconds = barSeconds;
        this.startMs = startMs;
        int count = barCount(barSeconds);
        if (Math.floorMod(startMs, count * barSeconds * 1_000) != 0) {
            throw new IllegalArgumentException("not the start of a block: " + startMs);
        }
        Map<Instrument, Bar[]> copy = HashMap.newHashMap(bars.size());
        bars.forEach((pair, of) -> {
            if (of.length != count) {
                throw new IllegalArgumentException(of.length + " bars instead of " + count);
            }
            copy.put(requireNonNull(pair, "pair"), of.clone());
        });
        this.bars = Map.copyOf(copy);
    }

    /** The hour made of these 10 s blocks. A minute that is missing is unknown. */
    public static BarChunk hour(long hourStartMs, List<BarChunk> minutes) {
        if (minutes.isEmpty()) {
            throw new IllegalArgumentException("no minutes");
        }
        String exchange = minutes.getFirst().exchange;
        Map<Instrument, Bar[]> bars = new HashMap<>();
        for (BarChunk minute : minutes) {
            long offsetMs = minute.startMs - hourStartMs;
            if (!minute.exchange.equals(exchange) || minute.barSeconds != 10
                    || offsetMs < 0 || offsetMs >= HOUR_MS) {
                throw new IllegalArgumentException(minute + " is not part of hour " + hourStartMs
                        + " of " + exchange);
            }
            int index = (int) (offsetMs / MINUTE_MS);
            minute.bars.forEach((pair, tens) -> {
                Bar[] hour = bars.computeIfAbsent(pair, p -> new Bar[60]);
                hour[index] = moreComplete(hour[index], join(tens));
            });
        }
        return new BarChunk(exchange, 60, hourStartMs, bars);
    }

    public String exchange() {
        return exchange;
    }

    public int barSeconds() {
        return barSeconds;
    }

    public long startMs() {
        return startMs;
    }

    public Set<Instrument> pairs() {
        return bars.keySet();
    }

    /** Null if unknown, {@link Bar#NONE} if nothing traded. */
    public Bar bar(Instrument pair, int index) {
        Objects.checkIndex(index, barCount(barSeconds));
        Bar[] of = bars.get(pair);
        return of == null ? null : of[index];
    }

    /**
     * Both blocks in one. A known bar beats an unknown one, and of two known bars the one with more
     * trades wins. The order makes no difference.
     */
    public BarChunk merge(BarChunk other) {
        if (!exchange.equals(other.exchange) || barSeconds != other.barSeconds
                || startMs != other.startMs) {
            throw new IllegalArgumentException("cannot merge " + this + " with " + other);
        }
        Map<Instrument, Bar[]> merged = new HashMap<>(bars);
        other.bars.forEach((pair, of) -> merged.merge(pair, of, BarChunk::merge));
        return new BarChunk(exchange, barSeconds, startMs, merged);
    }

    /** {@link #merge(BarChunk)} for the bars of one pair. */
    static Bar[] merge(Bar[] one, Bar[] other) {
        Bar[] merged = new Bar[one.length];
        for (int i = 0; i < merged.length; i++) {
            merged[i] = moreComplete(one[i], other[i]);
        }
        return merged;
    }

    @Override
    public String toString() {
        return "BarChunk[" + exchange + ", " + barSeconds + " s, " + startMs + ", "
                + bars.size() + " pairs]";
    }

    private static Bar moreComplete(Bar one, Bar other) {
        if (one == null) {
            return other;
        }
        return other == null || MOST_COMPLETE.compare(one, other) >= 0 ? one : other;
    }

    /** Null if one of them is unknown. */
    private static Bar join(Bar[] bars) {
        Bar joined = Bar.NONE;
        for (Bar bar : bars) {
            if (bar == null) {
                return null;
            }
            joined = joined.then(bar);
        }
        return joined;
    }

    private static int barCount(int barSeconds) {
        return switch (barSeconds) {
            case 10 -> 6;
            case 60 -> 60;
            default -> throw new IllegalArgumentException("bars of " + barSeconds + " s");
        };
    }
}

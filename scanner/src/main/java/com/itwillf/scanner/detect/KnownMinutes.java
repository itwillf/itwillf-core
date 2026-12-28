package com.itwillf.scanner.detect;

import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** Which minutes of each pair are known from the stored blocks. Not thread-safe. */
public final class KnownMinutes {

    private static final int DAY_MINUTES = 24 * 60;

    /** The start of the first minute. */
    private final long fromMs;
    private final Map<Instrument, BitSet> minutes = new HashMap<>();

    /** Nothing before {@code fromMs} may be added. */
    public KnownMinutes(long fromMs) {
        this.fromMs = fromMs;
    }

    public void add(BarChunk chunk) {
        int first = index(chunk.startMs());
        for (Instrument pair : chunk.pairs()) {
            BitSet known = minutes.computeIfAbsent(pair, p -> new BitSet(DAY_MINUTES));
            if (chunk.barSeconds() == 60) {
                for (int i = 0; i < 60; i++) {
                    if (chunk.bar(pair, i) != null) {
                        known.set(first + i);
                    }
                }
            } else if (isWhole(chunk, pair)) {
                known.set(first);
            }
        }
    }

    private static boolean isWhole(BarChunk minute, Instrument pair) {
        for (int i = 0; i < 6; i++) {
            if (minute.bar(pair, i) == null) {
                return false;
            }
        }
        return true;
    }

    /** Of the 1,440 whole minutes before now, which must be at least a day after the first one. */
    public int unknownInPastDay(Instrument pair, long nowMs) {
        BitSet known = minutes.getOrDefault(pair, new BitSet());
        int to = index(nowMs);
        return DAY_MINUTES - known.get(to - DAY_MINUTES, to).cardinality();
    }

    int pairs() {
        return minutes.size();
    }

    private int index(long ms) {
        return (int) ((ms - fromMs) / PastCandles.MINUTE_MS);
    }
}

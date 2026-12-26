package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Joins the one-second bars of one exchange into 10-second bars and hands them over a minute at a
 * time. Not thread-safe.
 *
 * <p>A minute is handed over once every connection that has pairs is half a minute past its end.
 * After that, corrections to it are ignored. A second that was never delivered is unknown.
 */
public final class BarRecorder implements BarSink {

    private static final int SECOND_MS = 1_000;
    private static final int MINUTE_MS = 60_000;
    /** How long after its end a minute can still be corrected. */
    private static final int CORRECTABLE_MS = 30_000;
    private static final int BAR_SECONDS = 10;
    private static final int BARS = 6;
    /** One bit for each second of a bar. */
    private static final long WHOLE_BAR = (1L << BAR_SECONDS) - 1;

    private final String exchange;
    private final Consumer<BarChunk> done;
    /** The end of the last second of each connection that has pairs. */
    private final Map<Integer, Long> closedUntilMs = new HashMap<>();
    /** The minutes not handed over yet, by start. */
    private final TreeMap<Long, Minute> minutes = new TreeMap<>();
    /** Minutes that start before this have been handed over. */
    private long handedOverUntilMs = Long.MIN_VALUE;

    public BarRecorder(String exchange, Consumer<BarChunk> done) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.done = requireNonNull(done, "done");
    }

    @Override
    public void closed(ClosedSecond second) {
        long endMs = second.startMs() + SECOND_MS;
        if (second.pairs().isEmpty()) {
            // Its last pair was dropped, so there is nothing left to wait for.
            closedUntilMs.remove(second.connection());
        } else {
            closedUntilMs.put(second.connection(), endMs);
            long minuteMs = startOfMinute(second.startMs());
            if (minuteMs >= handedOverUntilMs) {
                minutes.computeIfAbsent(minuteMs, start -> new Minute()).add(second);
            }
        }
        long slowestMs = endMs;
        if (!closedUntilMs.isEmpty()) {
            slowestMs = Long.MAX_VALUE;
            for (long untilMs : closedUntilMs.values()) {
                slowestMs = Math.min(slowestMs, untilMs);
            }
        }
        while (!minutes.isEmpty()
                && minutes.firstKey() + MINUTE_MS + CORRECTABLE_MS <= slowestMs) {
            handOverOldest();
        }
    }

    @Override
    public void unknown(Instrument pair, long startMs) {
        Minute minute = minutes.get(startOfMinute(startMs));
        if (minute != null) {
            minute.corrected.merge(pair, bit(startMs), (one, other) -> one | other);
        }
    }

    /** Hands over the unfinished minutes too. What is missing in them is unknown. */
    public void flush() {
        while (!minutes.isEmpty()) {
            handOverOldest();
        }
    }

    private void handOverOldest() {
        Map.Entry<Long, Minute> oldest = minutes.pollFirstEntry();
        handedOverUntilMs = oldest.getKey() + MINUTE_MS;
        done.accept(new BarChunk(exchange, BAR_SECONDS, oldest.getKey(), oldest.getValue().bars()));
    }

    private static long startOfMinute(long ms) {
        return Math.floorDiv(ms, MINUTE_MS) * (long) MINUTE_MS;
    }

    /** The bit that stands for this second in a set of the seconds of a minute. */
    private static long bit(long startMs) {
        return 1L << secondOfMinute(startMs);
    }

    private static int secondOfMinute(long startMs) {
        return Math.floorMod(startMs, MINUTE_MS) / SECOND_MS;
    }

    private static final class Minute {
        private final Map<Integer, Part> parts = new HashMap<>();
        /** Seconds that turned out to be incomplete after they were delivered. */
        final Map<Instrument, Long> corrected = new HashMap<>();

        void add(ClosedSecond second) {
            parts.computeIfAbsent(second.connection(), id -> new Part()).add(second);
        }

        Map<Instrument, Bar[]> bars() {
            Map<Instrument, Bar[]> bars = new HashMap<>();
            for (Part part : parts.values()) {
                // A pair that moved to another connection is in two parts.
                part.known().forEach((pair, known) -> bars.merge(pair,
                        part.bars(pair, known & ~corrected.getOrDefault(pair, 0L)),
                        BarChunk::merge));
            }
            return bars;
        }
    }

    /**
     * What one connection delivered in a minute. Only trades and unknown seconds are kept by pair,
     * so that a quiet pair costs nothing until the end of the minute.
     */
    private static final class Part {
        private final List<Stretch> stretches = new ArrayList<>(1);
        private final Map<Instrument, Bar[]> traded = new HashMap<>();
        private final Map<Instrument, Long> unknown = new HashMap<>();

        void add(ClosedSecond second) {
            if (stretches.isEmpty() || stretches.getLast().pairs != second.pairs()) {
                stretches.add(new Stretch(second.pairs()));
            }
            if (second.unknown().size() == second.pairs().size()) {
                return; // The same as a second that was never delivered.
            }
            long bit = bit(second.startMs());
            stretches.getLast().seconds |= bit;
            for (Instrument pair : second.unknown()) {
                unknown.merge(pair, bit, (one, other) -> one | other);
            }
            int index = secondOfMinute(second.startMs()) / BAR_SECONDS;
            second.traded().forEach((pair, bar) -> {
                Bar[] bars = traded.computeIfAbsent(pair, p -> new Bar[BARS]);
                bars[index] = bars[index] == null ? bar : bars[index].then(bar);
            });
        }

        /** The known seconds of each pair, before corrections. */
        Map<Instrument, Long> known() {
            Map<Instrument, Long> known = new HashMap<>();
            for (Stretch stretch : stretches) {
                for (Instrument pair : stretch.pairs) {
                    known.merge(pair, stretch.seconds, (one, other) -> one | other);
                }
            }
            unknown.forEach((pair, seconds) ->
                    known.computeIfPresent(pair, (p, all) -> all & ~seconds));
            return known;
        }

        Bar[] bars(Instrument pair, long known) {
            Bar[] trades = traded.get(pair);
            Bar[] bars = new Bar[BARS];
            for (int i = 0; i < BARS; i++) {
                if ((known >> i * BAR_SECONDS & WHOLE_BAR) == WHOLE_BAR) {
                    bars[i] = trades == null || trades[i] == null ? Bar.NONE : trades[i];
                }
            }
            return bars;
        }
    }

    /** Seconds in a row that share one set of pairs. */
    private static final class Stretch {
        final Set<Instrument> pairs;
        /** The seconds delivered, except those in which every pair was unknown. */
        long seconds;

        Stretch(Set<Instrument> pairs) {
            this.pairs = pairs;
        }
    }
}

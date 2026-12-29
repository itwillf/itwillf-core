package com.itwillf.scanner.detect;

import static com.itwillf.scanner.detect.PastCandles.MINUTE_MS;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;

/** The fetched pairs that wait to be stored together. */
final class FetchedDays {

    private final List<PastCandles.Day> days = new ArrayList<>();
    private long firstAt;

    void add(PastCandles.Day day) {
        if (days.isEmpty()) {
            firstAt = System.nanoTime();
        }
        days.add(day);
    }

    void remove(Instrument pair) {
        days.removeIf(day -> day.pair().equals(pair));
    }

    int size() {
        return days.size();
    }

    /** Whether the first of them has waited for this long. */
    boolean haveWaited(Duration time) {
        return !days.isEmpty() && System.nanoTime() - firstAt >= time.toNanos();
    }

    /** As hour blocks, one for all of the pairs. */
    List<BarChunk> chunks(String exchange) {
        Map<Long, Map<Instrument, Bar[]>> hours = new TreeMap<>();
        for (PastCandles.Day day : days) {
            for (int from = 0; from < day.minutes().length; from += 60) {
                hours.computeIfAbsent(day.fromMs() + from * MINUTE_MS, start -> new HashMap<>())
                        .put(day.pair(), Arrays.copyOfRange(day.minutes(), from, from + 60));
            }
        }
        List<BarChunk> chunks = new ArrayList<>();
        hours.forEach((startMs, bars) -> chunks.add(new BarChunk(exchange, 60, startMs, bars)));
        return chunks;
    }

    /** Leaves none. Returns the pairs with the time of their listing if they are new. */
    Map<Instrument, OptionalLong> takeAll() {
        Map<Instrument, OptionalLong> pairs = new HashMap<>();
        days.forEach(day -> pairs.put(day.pair(), day.listedAt()));
        days.clear();
        return pairs;
    }
}

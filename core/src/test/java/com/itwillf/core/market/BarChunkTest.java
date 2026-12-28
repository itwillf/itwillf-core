package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BarChunkTest {

    /** 10:00:00, the start of an hour. */
    private static final long T0 = 1_749_999_600_000L;
    private static final Instrument A = new Instrument("binance", "AUSDT", "A", "USDT");
    private static final Instrument B = new Instrument("binance", "BUSDT", "B", "USDT");
    private static final Bar SMALL = new Bar(10.0, 12.0, 9.0, 11.0, 100.0, 50.0, 3);
    private static final Bar LARGE = new Bar(11.0, 15.0, 8.0, 13.0, 200.0, 70.0, 5);

    @Test
    void mergeFillsUnknownBarsFromEitherSide() {
        BarChunk one = minute(T0, Map.of(A, bars(SMALL, null, Bar.NONE, null, null, null)));
        BarChunk other = minute(T0, Map.of(A, bars(null, LARGE, null, Bar.NONE, null, null)));

        BarChunk merged = one.merge(other);

        assertEquals("binance", merged.exchange());
        assertEquals(10, merged.barSeconds());
        assertEquals(T0, merged.startMs());
        assertEquals(Arrays.asList(SMALL, LARGE, Bar.NONE, Bar.NONE, null, null),
                read(merged, A, 6));
    }

    @Test
    void mergeGivesTheSameResultInAnyOrder() {
        Bar sameCount = new Bar(11.0, 15.0, 8.0, 13.0, 200.0, 71.0, 5);
        BarChunk one = minute(T0, Map.of(A, bars(SMALL, LARGE, LARGE, null, Bar.NONE, SMALL)));
        BarChunk other = minute(T0, Map.of(A, bars(LARGE, SMALL, sameCount, SMALL, LARGE, null)));

        List<Bar> merged = read(one.merge(other), A, 6);

        assertEquals(merged, read(other.merge(one), A, 6));
        assertEquals(LARGE, merged.get(0));
        assertEquals(LARGE, merged.get(1));
        assertEquals(LARGE, merged.get(4));
    }

    @Test
    void mergeKeepsPairsFoundOnOneSideOnly() {
        BarChunk one = minute(T0, Map.of(A, all(SMALL)));
        BarChunk other = minute(T0, Map.of(B, all(LARGE)));

        BarChunk merged = one.merge(other);

        assertEquals(Set.of(A, B), merged.pairs());
        assertEquals(SMALL, merged.bar(A, 5));
        assertEquals(LARGE, merged.bar(B, 5));
    }

    @Test
    void mergeRejectsAnotherPeriodOrExchange() {
        BarChunk chunk = minute(T0, Map.of());

        assertThrows(IllegalArgumentException.class,
                () -> chunk.merge(minute(T0 + 60_000, Map.of())));
        assertThrows(IllegalArgumentException.class,
                () -> chunk.merge(new BarChunk("binance", 60, T0, Map.of())));
        assertThrows(IllegalArgumentException.class,
                () -> chunk.merge(new BarChunk("bybit", 10, T0, Map.of())));
    }

    @Test
    void anHourJoinsSixBarsIntoOneMinute() {
        BarChunk first = minute(T0,
                Map.of(A, bars(Bar.NONE, SMALL, Bar.NONE, LARGE, Bar.NONE, Bar.NONE)));
        BarChunk last = minute(T0 + 59 * 60_000, Map.of(A, all(Bar.NONE)));

        BarChunk hour = BarChunk.hour(T0, List.of(last, first));

        assertEquals("binance", hour.exchange());
        assertEquals(60, hour.barSeconds());
        assertEquals(T0, hour.startMs());
        assertEquals(new Bar(10.0, 15.0, 8.0, 13.0, 300.0, 120.0, 8), hour.bar(A, 0));
        assertEquals(Bar.NONE, hour.bar(A, 59));
    }

    @Test
    void aMinuteWithAnUnknownBarIsUnknown() {
        BarChunk minute = minute(T0, Map.of(A, bars(SMALL, SMALL, SMALL, SMALL, SMALL, null),
                B, all(SMALL)));

        BarChunk hour = BarChunk.hour(T0, List.of(minute));

        assertNull(hour.bar(A, 0));
        assertEquals(18, hour.bar(B, 0).trades());
    }

    @Test
    void aMissingMinuteIsUnknownForEveryPair() {
        BarChunk hour = BarChunk.hour(T0, List.of(
                minute(T0, Map.of(A, all(Bar.NONE), B, all(Bar.NONE))),
                minute(T0 + 120_000, Map.of(A, all(Bar.NONE)))));

        assertEquals(Set.of(A, B), hour.pairs());
        assertEquals(Arrays.asList(Bar.NONE, null, Bar.NONE, null), read(hour, A, 4));
        assertEquals(Arrays.asList(Bar.NONE, null, null, null), read(hour, B, 4));
    }

    @Test
    void anHourRejectsMinutesThatDoNotBelongToIt() {
        assertThrows(IllegalArgumentException.class, () -> BarChunk.hour(T0, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> BarChunk.hour(T0, List.of(minute(T0 - 60_000, Map.of()))));
        assertThrows(IllegalArgumentException.class,
                () -> BarChunk.hour(T0, List.of(minute(T0 + 3_600_000, Map.of()))));
        assertThrows(IllegalArgumentException.class,
                () -> BarChunk.hour(T0, List.of(new BarChunk("binance", 60, T0, Map.of()))));
        assertThrows(IllegalArgumentException.class, () -> BarChunk.hour(T0, List.of(
                minute(T0, Map.of()), new BarChunk("bybit", 10, T0 + 60_000, Map.of()))));
    }

    @Test
    void rejectsAShapeItCannotHold() {
        assertThrows(IllegalArgumentException.class,
                () -> new BarChunk("binance", 30, T0, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> minute(T0 + 10_000, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new BarChunk("binance", 60, T0 + 60_000, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> minute(T0, Map.of(A, new Bar[5])));
    }

    @Test
    void cannotBeChangedFromOutside() {
        Bar[] bars = all(SMALL);
        BarChunk chunk = minute(T0, Map.of(A, bars));
        bars[0] = LARGE;

        assertEquals(SMALL, chunk.bar(A, 0));
        assertThrows(UnsupportedOperationException.class, () -> chunk.pairs().remove(A));
    }

    @Test
    void aPairItDoesNotHaveIsUnknown() {
        assertNull(minute(T0, Map.of(A, all(SMALL))).bar(B, 0));
    }

    private static BarChunk minute(long startMs, Map<Instrument, Bar[]> bars) {
        return new BarChunk("binance", 10, startMs, bars);
    }

    private static Bar[] bars(Bar... bars) {
        return bars;
    }

    private static Bar[] all(Bar bar) {
        Bar[] bars = new Bar[6];
        Arrays.fill(bars, bar);
        return bars;
    }

    private static List<Bar> read(BarChunk chunk, Instrument pair, int count) {
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            bars.add(chunk.bar(pair, i));
        }
        return bars;
    }
}

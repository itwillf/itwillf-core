package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BarRecorderTest {

    /** 10:00:00 */
    private static final long T0 = 1_749_999_600_000L;
    private static final Instrument A = new Instrument("binance", "AUSDT", "A", "USDT");
    private static final Instrument B = new Instrument("binance", "BUSDT", "B", "USDT");
    private static final Set<Instrument> ONLY_A = Set.of(A);
    private static final Set<Instrument> ONLY_B = Set.of(B);
    private static final Set<Instrument> BOTH = Set.of(A, B);
    private static final Bar Q = Bar.NONE;

    private final List<BarChunk> done = new ArrayList<>();
    private final BarRecorder recorder = new BarRecorder("binance", done::add);

    @Test
    void tenSecondsBecomeOneBar() {
        quiet(1, BOTH, 0, 10);
        second(1, BOTH, 10, Map.of(A, new Bar(10.0, 12.0, 9.0, 11.0, 100.0, 0.0, 3)), Set.of());
        quiet(1, BOTH, 11, 19);
        second(1, BOTH, 19, Map.of(A, new Bar(11.0, 15.0, 8.0, 13.0, 0.0, 50.0, 2)), Set.of());
        second(1, BOTH, 20, Map.of(A, new Bar(1.0, 1.0, 1.0, 1.0, 1.0, 0.0, 1)), Set.of());
        quiet(1, BOTH, 21, 90);

        BarChunk minute = only();
        assertEquals("binance", minute.exchange());
        assertEquals(10, minute.barSeconds());
        assertEquals(T0, minute.startMs());
        assertEquals(List.of(Q, new Bar(10.0, 15.0, 8.0, 13.0, 100.0, 50.0, 5),
                new Bar(1.0, 1.0, 1.0, 1.0, 1.0, 0.0, 1), Q, Q, Q), read(minute, A));
    }

    @Test
    void oneUnknownSecondMakesTheTenSecondBarUnknown() {
        quiet(1, BOTH, 0, 5);
        second(1, BOTH, 5, Map.of(A, bar(1), B, bar(1)), Set.of());
        second(1, BOTH, 6, Map.of(B, bar(2)), ONLY_A);
        quiet(1, BOTH, 7, 59);
        second(1, BOTH, 59, Map.of(), BOTH);
        quiet(1, BOTH, 60, 90);

        assertEquals(Arrays.asList(null, Q, Q, Q, Q, null), read(only(), A));
        assertEquals(Arrays.asList(bar(3), Q, Q, Q, Q, null), read(only(), B));
    }

    @Test
    void aQuietMinuteIsStoredAsQuietNotUnknown() {
        quiet(1, BOTH, 0, 90);

        assertEquals(BOTH, only().pairs());
        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), A));
    }

    @Test
    void waitsHalfAMinuteForCorrections() {
        quiet(1, BOTH, 0, 89);
        assertEquals(List.of(), done);
        recorder.unknown(A, T0 + 30_000);
        quiet(1, BOTH, 89, 90);
        recorder.unknown(A, T0 + 10_000);
        recorder.unknown(A, T0 + 60_000);
        quiet(1, BOTH, 90, 150);

        assertEquals(List.of(T0, T0 + 60_000), done.stream().map(BarChunk::startMs).toList());
        assertEquals(Arrays.asList(Q, Q, Q, null, Q, Q), read(done.get(0), A));
        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(done.get(0), B));
        assertEquals(Arrays.asList(null, Q, Q, Q, Q, Q), read(done.get(1), A));
    }

    @Test
    void waitsForTheSlowestConnection() {
        quiet(1, ONLY_A, 0, 1);
        quiet(2, ONLY_B, 0, 1);
        quiet(1, ONLY_A, 1, 150);
        quiet(2, ONLY_B, 1, 89);
        assertEquals(List.of(), done);
        second(2, ONLY_B, 89, Map.of(), ONLY_B);

        assertEquals(BOTH, only().pairs());
        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), B));
    }

    @Test
    void aConnectionWhosePairsWereAllDroppedDoesNotHoldBackTheMinute() {
        quiet(1, ONLY_A, 0, 30);
        quiet(2, ONLY_B, 0, 30);
        quiet(2, Set.of(), 30, 31);
        quiet(1, ONLY_A, 30, 90);

        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), A));
        assertEquals(Arrays.asList(Q, Q, Q, null, null, null), read(only(), B));
    }

    @Test
    void secondBarsReportsThatAConnectionLostItsLastPair() {
        SecondBars seconds = new SecondBars("binance", recorder);
        seconds.covered(1, ONLY_A, T0);
        seconds.covered(2, ONLY_B, T0);
        seconds.alive(1, T0 + 30_500);
        seconds.alive(2, T0 + 30_500);
        seconds.dropped(2, Set.of("BUSDT"));
        seconds.advance(T0 + 31_500);
        seconds.alive(1, T0 + 90_500);

        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), A));
        assertEquals(Arrays.asList(Q, Q, Q, null, null, null), read(only(), B));
    }

    @Test
    void theLastMinuteIsHandedOverWhenNoConnectionHasPairsLeft() {
        quiet(1, ONLY_A, 0, 60);
        quiet(1, Set.of(), 60, 89);
        assertEquals(List.of(), done);
        quiet(1, Set.of(), 89, 600);

        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), A));
    }

    @Test
    void aConnectionThatGetsPairsAgainIsWaitedForAgain() {
        quiet(1, ONLY_A, 0, 10);
        quiet(2, ONLY_B, 0, 10);
        quiet(2, Set.of(), 10, 20);
        quiet(2, ONLY_B, 20, 60);
        quiet(1, ONLY_A, 10, 100);
        assertEquals(List.of(), done);
        quiet(2, ONLY_B, 60, 90);

        assertEquals(Arrays.asList(Q, null, Q, Q, Q, Q), read(only(), B));
    }

    @Test
    void aPairAddedMidMinuteIsUnknownBeforeThat() {
        quiet(1, ONLY_A, 0, 25);
        quiet(1, BOTH, 25, 90);

        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), A));
        assertEquals(Arrays.asList(null, null, null, Q, Q, Q), read(only(), B));
    }

    @Test
    void aPairThatMovesToAnotherConnectionKeepsBothParts() {
        quiet(1, BOTH, 0, 20);
        second(2, ONLY_B, 19, Map.of(), ONLY_B);
        quiet(2, ONLY_B, 20, 90);
        quiet(1, ONLY_A, 20, 90);

        assertEquals(List.of(Q, Q, Q, Q, Q, Q), read(only(), B));
    }

    @Test
    void secondsOfAMinuteAlreadyHandedOverAreIgnored() {
        quiet(1, ONLY_A, 0, 90);
        quiet(2, ONLY_B, 50, 150);
        quiet(1, ONLY_A, 90, 150);

        assertEquals(List.of(T0, T0 + 60_000), done.stream().map(BarChunk::startMs).toList());
        assertEquals(ONLY_A, done.get(0).pairs());
        assertEquals(BOTH, done.get(1).pairs());
    }

    @Test
    void flushHandsOverThePartWeHave() {
        quiet(1, ONLY_A, 0, 75);
        recorder.unknown(A, T0 + 5_000);
        recorder.flush();
        recorder.flush();

        assertEquals(List.of(T0, T0 + 60_000), done.stream().map(BarChunk::startMs).toList());
        assertEquals(Arrays.asList(null, Q, Q, Q, Q, Q), read(done.get(0), A));
        assertEquals(Arrays.asList(Q, null, null, null, null, null), read(done.get(1), A));
    }

    /** Seconds from {@code from} up to but not including {@code to}, without a trade. */
    private void quiet(int connection, Set<Instrument> pairs, int from, int to) {
        for (int i = from; i < to; i++) {
            second(connection, pairs, i, Map.of(), Set.of());
        }
    }

    private void second(int connection, Set<Instrument> pairs, int index,
                        Map<Instrument, Bar> traded, Set<Instrument> unknown) {
        recorder.closed(new ClosedSecond("binance", connection, T0 + index * 1_000L, pairs,
                traded, unknown));
    }

    private static Bar bar(int trades) {
        return new Bar(1.0, 1.0, 1.0, 1.0, trades, 0.0, trades);
    }

    private BarChunk only() {
        assertEquals(1, done.size());
        return done.get(0);
    }

    private static List<Bar> read(BarChunk chunk, Instrument pair) {
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            bars.add(chunk.bar(pair, i));
        }
        return bars;
    }
}

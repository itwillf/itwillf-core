package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class SecondBarsTest {

    /** 10:00:00 */
    private static final long T0 = 1_750_000_000_000L;
    private static final Instrument A = new Instrument("binance", "AUSDT", "A", "USDT");
    private static final Instrument B = new Instrument("binance", "BUSDT", "B", "USDT");
    private static final Set<Instrument> BOTH = Set.of(A, B);

    private record Correction(Instrument pair, long startMs) {}

    private static final class Recorded implements BarSink {
        final List<ClosedSecond> closed = new ArrayList<>();
        final List<Correction> unknown = new ArrayList<>();

        @Override
        public void closed(ClosedSecond second) {
            closed.add(second);
        }

        @Override
        public void unknown(Instrument pair, long startMs) {
            unknown.add(new Correction(pair, startMs));
        }
    }

    private final Recorded sink = new Recorded();
    private final SecondBars bars = new SecondBars("binance", sink);

    @Test
    void tradesBecomeABarOfTheirOwnSecond() {
        bars.covered(1, Set.of(A), T0);
        trade(1, A, 10.0, 1.0, Side.BUY, T0 + 100, T0 + 100);
        trade(1, A, 12.0, 2.0, Side.SELL, T0 + 990, T0 + 1_010);
        trade(1, A, 11.0, 1.0, Side.BUY, T0 + 1_020, T0 + 1_030);
        bars.alive(1, T0 + 3_000);

        assertEquals(List.of(T0, T0 + 1_000), starts());
        ClosedSecond first = sink.closed.get(0);
        assertEquals("binance", first.exchange());
        assertEquals(1, first.connection());
        assertEquals(Map.of(A, new Bar(10.0, 12.0, 10.0, 12.0, 10.0, 24.0, 2)), first.traded());
        assertEquals(Map.of(A, new Bar(11.0, 11.0, 11.0, 11.0, 11.0, 0.0, 1)),
                sink.closed.get(1).traded());
    }

    @Test
    void aQuietPairIsKnownToBeQuiet() {
        bars.covered(1, BOTH, T0);
        trade(1, A, T0 + 100, T0 + 100);
        bars.alive(1, T0 + 2_000);

        ClosedSecond second = only();
        assertEquals(BOTH, second.pairs());
        assertEquals(Set.of(A), second.traded().keySet());
        assertEquals(Set.of(), second.unknown());
    }

    @Test
    void aSecondStaysOpenForHalfASecondPlusDelay() {
        bars.covered(1, Set.of(A), T0);
        trade(1, A, T0 + 300, T0 + 500);
        assertEquals(OptionalLong.of(200), bars.delayMs(1));

        bars.alive(1, T0 + 1_000 + 699);
        assertEquals(List.of(), starts());
        bars.alive(1, T0 + 1_000 + 700);
        assertEquals(List.of(T0), starts());
    }

    @Test
    void aSteadyDelayLosesNothing() {
        bars.covered(1, Set.of(A), T0);
        for (int i = 0; i < 600; i++) {
            long time = T0 + i * 100L;
            trade(1, A, time, time + 4_000);
        }
        bars.alive(1, T0 + 65_000);

        assertEquals(seconds(T0, 60), starts());
        for (ClosedSecond second : sink.closed) {
            assertEquals(Set.of(), second.unknown());
            assertEquals(10, second.traded().get(A).trades());
        }
        assertEquals(List.of(), sink.unknown);
        assertEquals(0, bars.lateTrades());
    }

    @Test
    void aStallLosesNothing() {
        bars.covered(1, BOTH, T0);
        promptTrades(0, 200);
        // Nothing comes for 5 s, then everything at once.
        for (int i = 200; i < 250; i++) {
            trade(1, A, T0 + i * 100L, T0 + 25_000);
        }
        promptTrades(250, 600);
        bars.alive(1, T0 + 61_000);

        assertAllKnown(60);
    }

    @Test
    void fallingBehindAndCatchingUpLosesNothing() {
        bars.covered(1, BOTH, T0);
        promptTrades(0, 200);
        // For a minute trades come at half speed, until they run 30 s behind. Then the rest comes.
        for (int i = 200; i < 500; i++) {
            trade(1, A, T0 + i * 100L, T0 + 20_000 + (i - 200) * 200L);
        }
        for (int i = 500; i < 800; i++) {
            trade(1, A, T0 + i * 100L, T0 + 80_000);
        }
        promptTrades(800, 1_200);
        bars.alive(1, T0 + 121_000);

        assertAllKnown(120);
    }

    @Test
    void aPairThatRunsFurtherBehindThanMostLosesNothing() {
        bars.covered(1, BOTH, T0);
        for (int i = 0; i < 600; i++) {
            long received = T0 + i * 100L;
            trade(1, i % 4 == 0 ? B : A, i % 4 == 0 ? received - 3_000 : received, received);
        }

        assertEquals(List.of(), sink.unknown);
        assertEquals(0, bars.lateTrades());
    }

    @Test
    void oneStragglerDoesNotHoldTheOthersUpForLong() {
        bars.covered(1, BOTH, T0);
        trade(1, A, T0 + 20_000, T0 + 20_000);
        trade(1, B, T0 + 12_000, T0 + 20_100);
        trade(1, A, T0 + 21_500, T0 + 21_500);

        assertEquals(seconds(T0, 21), starts());
    }

    @Test
    void aSilentConnectionNeverClosesAsQuiet() {
        bars.covered(1, BOTH, T0);
        bars.alive(1, T0 + 5_200);
        assertEquals(seconds(T0, 4), starts());

        bars.advance(T0 + 50_000);
        assertEquals(seconds(T0, 4), starts());
        bars.gap(1, new Gap("binance", Set.of("AUSDT", "BUSDT"), T0 + 5_200, Gap.OPEN));
        bars.advance(T0 + 50_499);
        bars.advance(T0 + 50_500);

        assertEquals(seconds(T0, 50), starts());
        for (ClosedSecond second : sink.closed.subList(4, 50)) {
            assertEquals(BOTH, second.unknown());
        }
        assertEquals(List.of(), sink.unknown);
    }

    @Test
    void aGapOnOnePairLeavesTheOthersKnown() {
        bars.covered(1, BOTH, T0);
        trade(1, A, T0 + 1_100, T0 + 1_100);
        trade(1, B, T0 + 1_100, T0 + 1_100);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 1_200, T0 + 2_300));
        bars.alive(1, T0 + 4_500);

        assertEquals(seconds(T0, 4), starts());
        assertEquals(List.of(Set.of(), Set.of(A), Set.of(A), Set.of()), unknowns());
        assertEquals(Set.of(B), sink.closed.get(1).traded().keySet());
    }

    @Test
    void aGapOverDeliveredSecondsCorrectsThem() {
        bars.covered(1, BOTH, T0);
        bars.alive(1, T0 + 4_500);
        Gap gap = new Gap("binance", Set.of("AUSDT"), T0 + 1_500, T0 + 2_500);
        bars.gap(1, gap);
        bars.gap(1, gap);

        assertEquals(List.of(new Correction(A, T0 + 1_000), new Correction(A, T0 + 2_000)),
                sink.unknown);
    }

    @Test
    void aSecondDeliveredAsUnknownIsNotCorrected() {
        bars.covered(1, BOTH, T0 + 300);
        bars.alive(1, T0 + 2_500);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 100, T0 + 1_100));
        trade(1, A, T0 + 500, T0 + 2_600);

        assertEquals(List.of(new Correction(A, T0 + 1_000)), sink.unknown);
    }

    @Test
    void correctionsReachBackTenMinutes() {
        bars.covered(1, Set.of(A), T0);
        bars.alive(1, T0 + 700_500);
        trade(1, A, T0 + 99_999, T0 + 700_600);
        assertEquals(List.of(), sink.unknown);
        trade(1, A, T0 + 100_000, T0 + 700_600);
        assertEquals(List.of(new Correction(A, T0 + 100_000)), sink.unknown);

        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 - 86_400_000, T0 + 700_000));
        assertEquals(600, sink.unknown.size());
        assertEquals(new Correction(A, T0 + 101_000), sink.unknown.get(1));
    }

    @Test
    void coverageStartsWithTheNextFullSecond() {
        bars.covered(1, Set.of(A), T0 + 300);
        trade(1, A, T0 + 400, T0 + 400);
        bars.alive(1, T0 + 2_500);

        assertEquals(seconds(T0, 2), starts());
        assertEquals(List.of(Set.of(A), Set.of()), unknowns());
        assertEquals(Map.of(), sink.closed.get(0).traded());
    }

    @Test
    void coverageEndsAnOpenGapForItsOwnPairsOnly() {
        bars.covered(1, BOTH, T0);
        bars.gap(1, new Gap("binance", Set.of("AUSDT", "BUSDT"), T0 + 200, Gap.OPEN));
        bars.covered(1, Set.of(A), T0 + 2_000);
        bars.alive(1, T0 + 3_500);

        assertEquals(List.of(BOTH, BOTH, Set.of(B)), unknowns());
    }

    @Test
    void aQuickReconnectDoesNotVouchForSecondsLeftOpenByTheOldConnection() {
        // Trades run 2 s late, so when the connection dies 10:00:03 to 10:00:05 are incomplete.
        bars.covered(1, Set.of(A), T0);
        trade(1, A, T0 + 3_200, T0 + 5_200);
        assertEquals(seconds(T0, 2), starts());
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 5_200, Gap.OPEN));
        bars.covered(1, Set.of(A), T0 + 5_300);
        bars.alive(1, T0 + 9_500);

        assertEquals(seconds(T0, 7), starts());
        assertEquals(List.of(Set.of(), Set.of(), Set.of(A), Set.of(A), Set.of(A), Set.of(A),
                Set.of()), unknowns());
    }

    @Test
    void smallLateVolumeIsIgnored() {
        lateVolume(0.9);

        assertEquals(List.of(), sink.unknown);
        assertEquals(1, bars.lateTrades());
    }

    @Test
    void largeLateVolumeMakesTheBarUnknown() {
        lateVolume(0.6);
        assertEquals(List.of(), sink.unknown);
        trade(1, A, 1.0, 0.5, Side.SELL, T0 + 200, T0 + 1_700);
        assertEquals(List.of(new Correction(A, T0)), sink.unknown);
        trade(1, A, 1.0, 50.0, Side.SELL, T0 + 200, T0 + 1_800);

        assertEquals(List.of(new Correction(A, T0)), sink.unknown);
        assertEquals(3, bars.lateTrades());
        assertEquals(1, only().traded().get(A).trades());
    }

    @Test
    void lateVolumeInAQuietSecondMakesItUnknown() {
        bars.covered(1, BOTH, T0);
        bars.alive(1, T0 + 1_500);
        trade(1, B, T0 + 900, T0 + 1_600);

        assertEquals(List.of(new Correction(B, T0)), sink.unknown);
    }

    @Test
    void aDelayOverFortyFiveSecondsIsAGapUntilItRecovers() {
        bars.covered(1, BOTH, T0);
        trade(1, A, T0 + 500, T0 + 46_500);
        assertEquals(OptionalLong.of(46_000), bars.delayMs(1));
        bars.alive(1, T0 + 48_500);
        assertEquals(List.of(BOTH, BOTH), unknowns());

        // The slow trade is more than 10 s old by now, so only the prompt one counts.
        trade(1, A, T0 + 56_600, T0 + 56_600);
        assertEquals(OptionalLong.of(0), bars.delayMs(1));
        for (Set<Instrument> unknown : unknowns().subList(2, sink.closed.size())) {
            assertEquals(Set.of(), unknown);
        }
        assertEquals(seconds(T0, 56), starts());
    }

    @Test
    void theDelayIsTheMedianOfThePastTenSeconds() {
        assertEquals(OptionalLong.empty(), bars.delayMs(1));
        bars.covered(1, Set.of(A), T0);
        assertEquals(OptionalLong.empty(), bars.delayMs(1));

        delayedTrade(100, T0 + 1_000);
        delayedTrade(9_000, T0 + 2_000);
        delayedTrade(300, T0 + 3_000);
        assertEquals(OptionalLong.of(300), bars.delayMs(1));
        delayedTrade(9_000, T0 + 10_999);
        delayedTrade(9_000, T0 + 11_000);
        assertEquals(OptionalLong.of(9_000), bars.delayMs(1));
        for (int i = 0; i < 5; i++) {
            delayedTrade(-50, T0 + 12_000);
        }
        assertEquals(OptionalLong.of(0), bars.delayMs(1));
        delayedTrade(700, T0 + 30_000);
        bars.alive(1, T0 + 60_000);
        assertEquals(OptionalLong.of(700), bars.delayMs(1));
    }

    @Test
    void aDroppedPairIsNoLongerDelivered() {
        bars.covered(1, BOTH, T0);
        bars.alive(1, T0 + 1_500);
        trade(1, B, T0 + 1_600, T0 + 1_600);
        bars.dropped(1, Set.of("BUSDT", "UNKNOWN"));
        trade(1, B, T0 + 1_700, T0 + 1_700);
        trade(1, B, T0 + 100, T0 + 1_700);
        bars.alive(1, T0 + 4_100);

        assertEquals(List.of(BOTH, Set.of(A)),
                sink.closed.stream().map(ClosedSecond::pairs).toList());
        assertEquals(Map.of(), sink.closed.get(1).traded());
        assertEquals(List.of(), sink.unknown);
    }

    @Test
    void aConnectionWithoutPairsStillClosesItsSeconds() {
        bars.covered(1, Set.of(A), T0);
        bars.dropped(1, Set.of("AUSDT"));
        bars.advance(T0 + 2_500);

        assertEquals(seconds(T0, 2), starts());
        assertEquals(Set.of(), sink.closed.get(0).pairs());
    }

    @Test
    void connectionsCloseIndependently() {
        bars.covered(1, Set.of(A), T0);
        bars.covered(2, Set.of(B), T0);
        trade(2, B, T0 + 100, T0 + 3_100);
        bars.alive(1, T0 + 2_500);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 2_500, Gap.OPEN));
        bars.advance(T0 + 3_500);

        assertEquals(List.of(1, 1, 1), sink.closed.stream().map(ClosedSecond::connection).toList());
        assertEquals(OptionalLong.empty(), bars.delayMs(1));
        assertEquals(OptionalLong.of(3_000), bars.delayMs(2));
    }

    @Test
    void aTradeFromTheFarFutureIsRejected() {
        bars.covered(1, BOTH, T0);
        trade(1, A, T0 + 11_200, T0 + 1_200);
        trade(1, B, T0 + 11_201, T0 + 1_200);
        assertEquals(OptionalLong.of(0), bars.delayMs(1));
        bars.alive(1, T0 + 12_500);

        assertEquals(seconds(T0, 12), starts());
        assertEquals(Set.of(B), sink.closed.get(1).unknown());
        assertEquals(Set.of(), sink.closed.get(11).unknown());
        assertEquals(Set.of(A), sink.closed.get(11).traded().keySet());
    }

    @Test
    void eventsForUnknownPairsAndConnectionsAreIgnored() {
        trade(1, A, T0, T0);
        bars.alive(1, T0);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0, Gap.OPEN));
        bars.dropped(1, Set.of("AUSDT"));
        bars.covered(1, Set.of(A), T0);
        trade(1, B, T0 + 100, T0 + 100);
        trade(1, B, T0 - 1, T0 + 100);
        trade(1, B, T0 + 60_000, T0 + 100);
        bars.gap(1, new Gap("binance", Set.of("BUSDT"), T0, Gap.OPEN));
        bars.alive(1, T0 + 2_000);

        assertEquals(Set.of(A), only().pairs());
        assertEquals(Map.of(), only().traded());
        assertEquals(Set.of(), only().unknown());
        assertEquals(0, bars.lateTrades());
    }

    @Test
    void tradesFromBeforeCoverageAreNotLate() {
        bars.covered(1, Set.of(A), T0);
        trade(1, A, T0 - 20, T0 + 10);

        assertEquals(0, bars.lateTrades());
    }

    @Test
    void secondsShareTheirPairsUntilThoseChange() {
        bars.covered(1, Set.of(A), T0);
        bars.alive(1, T0 + 2_500);
        bars.covered(1, BOTH, T0 + 3_000);
        bars.alive(1, T0 + 3_500);

        assertSame(sink.closed.get(0).pairs(), sink.closed.get(1).pairs());
        assertEquals(BOTH, sink.closed.get(2).pairs());
        assertFalse(sink.closed.get(2).unknown().contains(A));
        assertTrue(sink.closed.get(2).unknown().contains(B));
    }

    @Test
    void aConnectionThatDiesWhileFallingBehindLeavesNoSecondKnownAndQuiet() {
        bars.covered(1, BOTH, T0);
        for (int i = 0; i < 50; i++) {
            trade(1, A, T0 + i * 100L, T0 + i * 100L);
        }
        for (int i = 0; i < 10; i++) {
            trade(1, A, T0 + 5_000 + i * 100L, T0 + 8_000 + i * 100L);
        }
        bars.gap(1, new Gap("binance", Set.of("AUSDT", "BUSDT"), T0 + 8_900, Gap.OPEN));
        bars.advance(T0 + 20_000);

        assertEquals(seconds(T0, 19), starts());
        for (Instrument pair : BOTH) {
            for (ClosedSecond second : sink.closed) {
                boolean unknown = second.unknown().contains(pair)
                        || sink.unknown.contains(new Correction(pair, second.startMs()));
                assertEquals(second.startMs() >= T0 + 5_000, unknown,
                        pair.symbol() + " at " + (second.startMs() - T0));
            }
        }
    }

    @Test
    void anOpenGapReachesBackByTheHighestDelayOfThePastTenSeconds() {
        bars.covered(1, Set.of(A), T0);
        delayedTrade(8_000, T0 + 9_000);
        delayedTrade(2_000, T0 + 20_000);
        delayedTrade(0, T0 + 24_000);
        delayedTrade(0, T0 + 24_000);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 24_000, Gap.OPEN));

        // The 8 s delay is too old to count, so the gap starts at 10:00:22.
        assertEquals(List.of(new Correction(A, T0 + 22_000)), sink.unknown);
    }

    @Test
    void aBurstDoesNotPileUpGaps() {
        bars.covered(1, Set.of(A), T0);
        bars.alive(1, T0 + 1_500);
        for (int i = 0; i < 100; i++) {
            trade(1, A, T0 + 60_000, T0 + 1_600 + i);
        }
        Gap gap = new Gap("binance", Set.of("AUSDT"), T0 + 3_100, T0 + 3_900);
        bars.gap(1, gap);
        bars.gap(1, gap);
        bars.gap(1, new Gap("binance", Set.of("AUSDT"), T0 + 3_200, T0 + 3_800));

        assertEquals(2, bars.gapsHeld(1));
        bars.alive(1, T0 + 5_500);
        assertEquals(List.of(Set.of(), Set.of(A), Set.of(), Set.of(A), Set.of()), unknowns());
    }

    /** Ten trades a second of A, by number, that come at once. */
    private void promptTrades(int from, int to) {
        for (int i = from; i < to; i++) {
            trade(1, A, T0 + i * 100L, T0 + i * 100L);
        }
    }

    private void assertAllKnown(int count) {
        assertEquals(0, bars.lateTrades());
        assertEquals(List.of(), sink.unknown);
        assertEquals(seconds(T0, count), starts());
        for (ClosedSecond second : sink.closed) {
            assertEquals(Set.of(), second.unknown());
            assertEquals(10, second.traded().get(A).trades());
        }
    }

    /** A second with a volume of 100 in all, {@code late} of it after the close. */
    private void lateVolume(double late) {
        bars.covered(1, BOTH, T0);
        trade(1, A, 1.0, 100.0 - late, Side.BUY, T0 + 100, T0 + 100);
        bars.alive(1, T0 + 1_500);
        trade(1, A, 1.0, late, Side.BUY, T0 + 200, T0 + 1_600);
    }

    private void delayedTrade(long delayMs, long receivedMs) {
        trade(1, A, receivedMs - delayMs, receivedMs);
    }

    private void trade(int connection, Instrument pair, long timeMs, long receivedMs) {
        trade(connection, pair, 1.0, 1.0, Side.BUY, timeMs, receivedMs);
    }

    private void trade(int connection, Instrument pair, double price, double quantity, Side side,
                       long timeMs, long receivedMs) {
        bars.trade(connection,
                new Trade("binance", pair.symbol(), price, quantity, side, timeMs, 1L), receivedMs);
    }

    private ClosedSecond only() {
        assertEquals(1, sink.closed.size());
        return sink.closed.get(0);
    }

    private List<Long> starts() {
        return sink.closed.stream().map(ClosedSecond::startMs).toList();
    }

    private List<Set<Instrument>> unknowns() {
        return sink.closed.stream().map(ClosedSecond::unknown).toList();
    }

    private static List<Long> seconds(long fromMs, int count) {
        return LongStream.range(0, count).mapToObj(i -> fromMs + i * 1_000).toList();
    }
}

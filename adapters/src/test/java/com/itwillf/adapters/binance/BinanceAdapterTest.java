package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.RecordingListener;
import com.itwillf.adapters.testing.RecordingListener.Call;
import com.itwillf.adapters.testing.RecordingListener.Connected;
import com.itwillf.adapters.testing.RecordingListener.Covered;
import com.itwillf.adapters.testing.RecordingListener.Dropped;
import com.itwillf.adapters.testing.RecordingListener.Gapped;
import com.itwillf.adapters.testing.RecordingListener.Traded;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BinanceAdapterTest {

    private static final String A = "AAAUSDT";
    private static final String B = "BBBUSDT";
    private static final Duration NEVER = Duration.ofHours(23);

    private final FakeBinance binance = new FakeBinance();
    private final RecordingListener listener = new RecordingListener();
    private BinanceAdapter adapter;

    // Changed by the tests that need other values.
    private URI stream = binance.settings().stream();
    private int pairsPerConnection = 400;
    private Duration refresh = Duration.ofMillis(200);
    private Duration rotateAfter = NEVER;
    private Duration overlap = Duration.ofMillis(200);
    private Duration silence = Duration.ofSeconds(2);
    private Duration quiet = Duration.ofSeconds(1);
    private Duration answer = Duration.ofSeconds(1);
    private Duration backoffMin = Duration.ofMillis(100);
    private Duration backoffMax = Duration.ofSeconds(1);
    private Duration messageInterval = Duration.ofMillis(20);

    @AfterEach
    void close() {
        if (adapter != null) {
            adapter.close();
        }
        binance.close();
    }

    private void start(MarketListener to) {
        adapter = new BinanceAdapter(new BinanceSettings(binance.settings().rest(), stream, pairsPerConnection,
                refresh, rotateAfter, overlap, silence, quiet, answer, backoffMin, backoffMax,
                messageInterval, binance.settings().weightPerMinute()));
        adapter.start(to);
    }

    /** Lists the pairs, starts, and waits until they are covered and the connection is up. */
    private void watch(String... symbols) {
        list(symbols);
        start(listener);
        for (String symbol : symbols) {
            listener.awaitCovered(symbol, 1);
        }
        listener.await("connection", () -> listener.calls(Connected.class).contains(new Connected(0, true)));
    }

    private void list(String... symbols) {
        binance.list(List.of(symbols).stream().map(BinanceAdapterTest::pair).toArray(Instrument[]::new));
    }

    private static Instrument pair(String symbol) {
        return new Instrument("binance", symbol, symbol.replace("USDT", ""), "USDT");
    }

    private void trade(String symbol, long id) {
        binance.trade(symbol, 2.0, 3.0, Side.BUY, id);
    }

    private List<Gap> gaps() {
        return listener.calls(Gapped.class).stream().map(Gapped::gap).toList();
    }

    private void assertNothingLost() {
        assertEquals(List.of(), gaps());
        assertEquals(List.of(new Connected(0, false), new Connected(0, true)), listener.calls(Connected.class));
    }

    private long timeOf(String symbol, long id) {
        return listener.calls(Traded.class).stream().map(Traded::trade)
                .filter(trade -> trade.symbol().equals(symbol) && trade.id() == id)
                .findFirst().orElseThrow().timeMs();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // Ids

    @Test
    void aMissingIdIsAGapForThatPairOnly() {
        watch(A, B);

        trade(A, 5);
        trade(B, 1);
        trade(A, 6);
        sleep(5);
        trade(A, 9);
        trade(B, 2);
        listener.awaitTrade(B, 2);

        assertEquals(List.of(5L, 6L, 9L), listener.ids(A));
        assertEquals(List.of(new Gap("binance", Set.of(A), timeOf(A, 6), timeOf(A, 9))), gaps());
    }

    @Test
    void readsATrickleOfTradesInBatches() {
        list("BTCUSDT");
        start(listener);
        listener.awaitCovered("BTCUSDT", 1);
        for (int id = 1; id <= 300; id++) {
            trade("BTCUSDT", id);
            sleep(3);
        }
        listener.awaitTrade("BTCUSDT", 300);
        List<Long> arrivals = listener.calls(Traded.class).stream().map(Traded::receivedMs).toList();
        assertEquals(LongStream.rangeClosed(1, 300).boxed().toList(), listener.ids("BTCUSDT"));
        long pauses = IntStream.range(1, arrivals.size())
                .filter(i -> arrivals.get(i) - arrivals.get(i - 1) >= 50).count();
        assertTrue(pauses >= 5, "arrived at " + arrivals);
    }

    @Test
    void aSteadyFeedIsReadSoonAfterItArrives() {
        watch(A);
        for (int id = 1; id <= 1_000; id++) {
            trade(A, id);
            sleep(2);
        }
        listener.awaitTrade(A, 1_000);

        // It is 100 to 200 ms on a good machine. The limit leaves room for a slow one.
        long[] delays = listener.calls(Traded.class).stream()
                .mapToLong(traded -> traded.receivedMs() - traded.trade().timeMs()).sorted().toArray();
        long median = delays[delays.length / 2];
        assertTrue(median < 500, "median delay " + median + " ms");
    }

    @Test
    void aJumpAcrossAReconnectIsNotASecondGap() {
        watch(A);
        trade(A, 5);
        listener.awaitTrade(A, 5);

        binance.cutConnections();
        listener.awaitCovered(A, 2);
        binance.repeatLast(A);
        trade(A, 9);
        trade(A, 10);
        listener.awaitTrade(A, 10);

        assertEquals(List.of(5L, 9L, 10L), listener.ids(A));
        assertEquals(1, gaps().size());
        assertEquals(Gap.OPEN, gaps().getFirst().toMs());
    }

    @Test
    void tradesBeforeTheAnswerAreNotPassedOn() {
        binance.answerRequests(false);
        list(A);
        start(listener);
        FakeBinance.await("request", () -> binance.connections() == 1 && !binance.messagesOn(0).isEmpty());
        sleep(50);
        trade(A, 1);
        long after = System.currentTimeMillis();
        binance.answerRequests(true);
        trade(A, 2);
        listener.awaitTrade(A, 2);

        assertEquals(List.of(2L), listener.ids(A));
        assertTrue(listener.calls(Covered.class).getFirst().fromMs() >= after - 1);
        assertEquals(List.of(), gaps());
    }

    @Test
    void anUnreadableMessageDoesNotBreakTheConnection() {
        watch(A);
        trade(A, 1);

        binance.sendToAll("not JSON");
        binance.sendToAll("{\"data\":{\"e\":\"aggTrade\",\"s\":\"" + A + "\",\"a\":2,\"p\":\"0\",\"q\":\"1\","
                + "\"T\":1766700000000,\"m\":true}}");
        trade(A, 3);
        listener.awaitTrade(A, 3);

        assertEquals(List.of(new Gap("binance", Set.of(A), timeOf(A, 1), timeOf(A, 3))), gaps());
        assertEquals(1, binance.connections());
    }

    @Test
    void aTradeFromTheFutureDoesNotDistortLaterGaps() {
        watch(A);
        trade(A, 1);
        tradeFromTheFuture(A, 2);
        listener.awaitTrade(A, 2);
        sleep(20);
        trade(A, 3);
        sleep(20);
        trade(A, 5);
        listener.awaitTrade(A, 5);

        assertEquals(List.of(new Gap("binance", Set.of(A), timeOf(A, 3), timeOf(A, 5))), gaps());
    }

    @Test
    void aTradeFromTheFutureDoesNotDelayCoverageAfterAReconnect() {
        watch(A);
        tradeFromTheFuture(A, 1);
        listener.awaitTrade(A, 1);

        binance.cutConnections();
        listener.awaitCovered(A, 2);
        long now = System.currentTimeMillis();
        tradeFromTheFuture(A, 1); // Still recognised as a repetition.
        trade(A, 2);
        listener.awaitTrade(A, 2);

        assertTrue(listener.calls(Covered.class).getLast().fromMs() <= now);
        assertEquals(List.of(1L, 2L), listener.ids(A));
    }

    @Test
    void aTradeFromTheFutureBeforeTheAnswerDoesNotDelayCoverage() {
        binance.answerRequests(false);
        list(A);
        start(listener);
        FakeBinance.await("request", () -> binance.connections() == 1 && !binance.messagesOn(0).isEmpty());
        sleep(50);
        tradeFromTheFuture(A, 1);
        binance.answerRequests(true);
        listener.awaitCovered(A, 1);

        long ahead = listener.calls(Covered.class).getFirst().fromMs() - System.currentTimeMillis();
        // Coverage starts a millisecond after the trade.
        assertTrue(ahead <= 10_001, "covered from " + ahead + " ms ahead");
    }

    @Test
    void aGapFoundByATradeFromTheFutureEndsSoon() {
        watch(A);
        trade(A, 1);
        tradeFromTheFuture(A, 3);
        listener.awaitTrade(A, 3);

        assertEquals(1, gaps().size());
        assertEquals(timeOf(A, 1), gaps().getFirst().fromMs());
        long ahead = gaps().getFirst().toMs() - System.currentTimeMillis();
        assertTrue(ahead <= 10_000, "the gap ends " + ahead + " ms ahead");
    }

    /** Always the same time, in the year 2100. */
    private void tradeFromTheFuture(String symbol, long id) {
        binance.sendToAll("{\"data\":{\"e\":\"aggTrade\",\"s\":\"" + symbol + "\",\"a\":" + id
                + ",\"p\":\"2\",\"q\":\"3\",\"T\":4102444800000,\"m\":true}}");
    }

    // Rotation

    @ParameterizedTest
    @ValueSource(longs = {50, -50})
    void rotationLosesAndRepeatsNothing(long behindMs) {
        // The third connection is even with the second, so that the second rotation is clean too.
        if (behindMs > 0) {
            binance.delay(0, behindMs, behindMs);
        } else {
            binance.delay(-behindMs, 0, 0);
        }
        rotateAfter = Duration.ofSeconds(1);
        watch(A);

        long id = 0;
        while (binance.connections() < 2 || !binance.isClosed(0)) {
            trade(A, ++id);
            sleep(5);
            assertTrue(id < 4_000, "no rotation");
        }
        for (int more = 0; more < 20; more++) {
            trade(A, ++id);
            sleep(5);
        }
        listener.awaitTrade(A, id);

        assertEquals(LongStream.rangeClosed(1, id).boxed().toList(), listener.ids(A));
        assertNothingLost();
        assertEquals(1, listener.calls(Covered.class).size());
    }

    @Test
    void rotationWaitsForAnOldSocketFurtherBehindThanTheOverlap() {
        binance.delay(1_000);
        watch(A, B);
        binance.announceShutdown(); // Arrives, and starts the rotation, in 1,000 ms.
        long start = System.nanoTime();

        long id = 0;
        long idOfA = 0;
        while (binance.connections() < 2 || !binance.isClosed(0)) {
            trade(B, ++id);
            if (idOfA == 0 && System.nanoTime() - start > 800_000_000L) {
                trade(A, ++idOfA); // Only the old socket gets this, and is late with it.
            } else if (idOfA == 1 && binance.connections() == 2 && binance.isSubscribed(1, A)) {
                trade(A, ++idOfA);
            }
            sleep(5);
            assertTrue(id < 4_000, "no rotation");
        }
        trade(A, ++idOfA);
        trade(B, ++id);
        listener.awaitTrade(A, idOfA);
        listener.awaitTrade(B, id);

        assertEquals(List.of(1L, 2L, 3L), listener.ids(A));
        assertEquals(LongStream.rangeClosed(1, id).boxed().toList(), listener.ids(B));
        assertNothingLost();
        assertEquals(1, coveredTimes(A));
    }

    @Test
    void anOldSocketThatDiesBeforeItCatchesUpIsAGapForAQuietPair() {
        binance.delay(1_000);
        watch(A, B);
        binance.announceShutdown();
        long start = System.nanoTime();

        long id = 0;
        long subscribed = 0;
        boolean tradedA = false;
        // Well after the overlap, but before the old socket can answer the ping.
        while (subscribed == 0 || System.nanoTime() - subscribed < 500_000_000L) {
            trade(B, ++id);
            if (!tradedA && System.nanoTime() - start > 800_000_000L) {
                trade(A, 1); // Lost with the old socket.
                tradedA = true;
            }
            if (subscribed == 0 && binance.connections() == 2 && binance.isSubscribed(1, B)) {
                subscribed = System.nanoTime();
            }
            sleep(5);
            assertTrue(id < 4_000, "no rotation");
        }
        binance.cutConnection(0);
        listener.awaitCovered(A, 2);
        trade(A, 2);
        listener.awaitTrade(A, 2);

        assertEquals(List.of(2L), listener.ids(A));
        assertEquals(List.of(Set.of(A)), gaps().stream().filter(gap -> gap.toMs() == Gap.OPEN)
                .map(Gap::symbols).toList());
    }

    @Test
    void anOldSocketThatDoesNotAnswerThePingNeedsProofForEachPair() {
        silence = Duration.ofSeconds(1);
        binance.answerPings(false);
        watch(A, B);
        trade(B, 1);
        listener.awaitTrade(B, 1);
        binance.announceShutdown();
        FakeBinance.await("subscription", () -> binance.connections() == 2 && binance.isSubscribed(1, B));
        long subscribed = System.nanoTime();

        long id = 1;
        while (!binance.isClosed(0)) {
            trade(B, ++id);
            sleep(5);
            assertTrue(id < 4_000, "no rotation");
        }
        assertTrue(System.nanoTime() - subscribed >= 900_000_000L, "the old socket got no time to answer");
        listener.awaitCovered(A, 2);
        trade(B, ++id);
        listener.awaitTrade(B, id);

        // The old socket cannot vouch for A. The ids of B speak for themselves.
        assertEquals(List.of(Set.of(A)), gaps().stream().map(Gap::symbols).toList());
        assertEquals(Gap.OPEN, gaps().getFirst().toMs());
        assertEquals(LongStream.rangeClosed(1, id).boxed().toList(), listener.ids(B));
        assertEquals(1, coveredTimes(B));
        assertEquals(2, binance.connections());
    }

    private long coveredTimes(String symbol) {
        return listener.calls(Covered.class).stream().filter(call -> call.pairs().contains(pair(symbol))).count();
    }

    @Test
    void aNextSocketThatIsRefusedAPairDoesNotTakeOver() {
        backoffMin = Duration.ofSeconds(1); // Leaves time to end the refusal before the next attempt.
        watch(A, B);
        binance.refusePair(B, true);
        binance.announceShutdown();
        FakeBinance.await("refusal", () -> binance.connections() == 2 && binance.isClosed(1));
        binance.refusePair(B, false);
        assertFalse(binance.isClosed(0), "the old socket must stay");
        trade(A, 1);
        trade(B, 1);

        FakeBinance.await("replacement", () -> binance.connections() == 3 && binance.isClosed(0));
        trade(A, 2);
        trade(B, 2);
        listener.awaitTrade(B, 2);

        assertEquals(List.of(1L, 2L), listener.ids(A));
        assertEquals(List.of(1L, 2L), listener.ids(B));
        assertNothingLost();
    }

    @Test
    void aNextSocketThatIsToldToLeaveIsReplacedAfterItTookOver() {
        overlap = Duration.ofMillis(500);
        watch(A);
        binance.announceShutdown();
        FakeBinance.await("subscription", () -> binance.connections() == 2 && binance.isSubscribed(1, A));
        binance.announceShutdown(1);
        trade(A, 1);
        assertFalse(binance.isClosed(0), "the rotation was over too early for this test");

        FakeBinance.await("replacement", () -> binance.isClosed(0));
        trade(A, 2);
        FakeBinance.await("second replacement", () -> binance.connections() == 3 && binance.isClosed(1));
        trade(A, 3);
        listener.awaitTrade(A, 3);

        assertEquals(List.of(1L, 2L, 3L), listener.ids(A));
        assertNothingLost();
    }

    @Test
    void ourPingsCountTowardsTheMessageLimit() {
        overlap = NEVER; // Every change of the pair list now causes another ping.
        quiet = NEVER; // And nothing else does.
        messageInterval = Duration.ofMillis(300);
        silence = Duration.ofSeconds(10);
        binance.pingEvery(Duration.ofHours(1));
        watch(A);
        binance.announceShutdown();
        FakeBinance.await("ping", () -> binance.messagesOn(0).size() == 2);
        list(A, B);
        FakeBinance.await("second ping", () -> binance.messagesOn(0).size() == 4);
        list(A, B, "CCCUSDT");
        FakeBinance.await("third ping", () -> binance.messagesOn(0).size() == 6);

        List<Long> messages = binance.messagesOn(0);
        assertTrue(messages.get(5) - messages.get(0) >= 1_000_000_000L, "6 messages in a second");
    }

    @Test
    void aQuietPairIsNotLostInARotation() {
        rotateAfter = Duration.ofMillis(500);
        binance.pingEvery(Duration.ofMillis(1_500)); // Only our own ping gets a quick sign of life.
        watch(A);

        FakeBinance.await("second rotation", () -> binance.connections() >= 3 && binance.isClosed(1));

        assertNothingLost();
    }

    @Test
    void serverShutdownStartsARotation() {
        watch(A);
        trade(A, 1);
        listener.awaitTrade(A, 1);

        binance.announceShutdown();
        FakeBinance.await("replacement", () -> binance.connections() == 2 && binance.isClosed(0));
        trade(A, 2);
        listener.awaitTrade(A, 2);

        assertEquals(List.of(1L, 2L), listener.ids(A));
        assertNothingLost();
    }

    @Test
    void aReplacedSocketLeavesNoTimerBehind() {
        silence = Duration.ofMillis(500);
        watch(A);
        for (int replaced = 0; replaced < 6; replaced++) {
            int old = replaced;
            binance.announceShutdown(old);
            FakeBinance.await("replacement", () -> binance.connections() == old + 2 && binance.isClosed(old));
        }

        // Pair list, silence, quiet, the end of the present socket's time, and a pause in reading or sending.
        FakeBinance.await("end of the old timers", () -> adapter.waitingTimers() <= 6);
        assertNothingLost();
    }

    @Test
    void rotationSurvivesTheOldSocketDyingFirst() {
        overlap = Duration.ofSeconds(10);
        quiet = NEVER; // The only ping is the one of the rotation.
        binance.answerPings(false); // Only the ids can show that nothing is lost.
        watch(A);
        trade(A, 1);
        listener.awaitTrade(A, 1);
        binance.announceShutdown();
        // The ping shows that the adapter knows of the second subscription.
        FakeBinance.await("ping", () -> binance.pingsOn(0) == 1);
        trade(A, 2);
        trade(A, 3);
        binance.awaitRead(1); // Without a trade on the new socket, no id shows anything.

        binance.cutConnection(0);
        trade(A, 4);
        listener.awaitTrade(A, 4);

        assertEquals(List.of(1L, 2L, 3L, 4L), listener.ids(A));
        assertNothingLost();
    }

    @Test
    void anOldSocketThatDiesBeforeItsSuccessorIsReadyIsAGap() {
        watch(A);
        trade(A, 1);
        listener.awaitTrade(A, 1);
        binance.answerRequests(false);
        binance.announceShutdown();
        binance.awaitConnections(2);
        FakeBinance.await("request", () -> !binance.messagesOn(1).isEmpty());

        binance.cutConnection(0);
        listener.await("gap", () -> !gaps().isEmpty());
        binance.answerRequests(true);
        listener.awaitCovered(A, 2);
        listener.await("connection", () -> listener.calls(Connected.class).size() == 4);

        assertEquals(Set.of(A), gaps().getFirst().symbols());
        assertEquals(Gap.OPEN, gaps().getFirst().toMs());
        assertEquals(2, binance.connections());
    }

    @Test
    void anOldSocketThatIsSilentDuringARotationIsAGap() {
        overlap = Duration.ofMillis(300);
        watch(A, B);
        trade(A, 1);
        trade(B, 1);
        listener.awaitTrade(B, 1);
        binance.announceShutdown();
        binance.goSilent();
        FakeBinance.await("subscription", () -> binance.connections() == 2 && binance.isSubscribed(1, B));
        trade(A, 2);

        listener.awaitTrade(A, 2);

        // The ids of A show that nothing is missing. B may have been traded while nobody listened.
        assertEquals(1, gaps().size());
        assertEquals(Set.of(B), gaps().getFirst().symbols());
        listener.awaitCovered(B, 2);
        assertEquals(List.of(1L, 2L), listener.ids(A));
    }

    @Test
    void pairListChangesDuringARotationReachBothSockets() {
        overlap = Duration.ofSeconds(1);
        watch(A, B);
        binance.announceShutdown();
        FakeBinance.await("subscription", () -> binance.connections() == 2 && binance.isSubscribed(1, B));

        list(A, "CCCUSDT");
        listener.awaitCovered("CCCUSDT", 1);
        trade(B, 1);
        trade("CCCUSDT", 1);
        listener.awaitTrade("CCCUSDT", 1);
        assertFalse(binance.isClosed(0), "the rotation was over too early for this test");
        FakeBinance.await("replacement", () -> binance.isClosed(0));
        trade(A, 1);
        trade(B, 2);
        trade("CCCUSDT", 2);
        listener.awaitTrade("CCCUSDT", 2);

        assertEquals(List.of(1L), listener.ids(A));
        assertEquals(List.of(), listener.ids(B));
        assertEquals(List.of(1L, 2L), listener.ids("CCCUSDT"));
        assertEquals(List.of(new Dropped(0, Set.of(B))), listener.calls(Dropped.class));
        assertNothingLost();
    }

    @Test
    void tooManyHeldTradesEndTheRotation() {
        overlap = NEVER;
        AtomicBoolean gap = new AtomicBoolean();
        List<Long> ids = new ArrayList<>();
        // The usual listener would search 200,000 trades again and again.
        list(A);
        start(new RecordingListener() {
            @Override
            public void onTrade(int connection, Trade trade, long receivedMs) {
                synchronized (ids) {
                    ids.add(trade.id());
                }
            }

            @Override
            public void onGap(int connection, Gap lost) {
                gap.set(true);
            }
        });
        binance.awaitSubscribed(A);
        trade(A, 1);
        binance.announceShutdown();
        FakeBinance.await("subscription", () -> binance.connections() == 2 && binance.isSubscribed(1, A));

        for (long id = 2; id <= 200_100; id++) {
            trade(A, id);
        }
        FakeBinance.await("replacement", () -> binance.isClosed(0));
        trade(A, 200_101);
        FakeBinance.await("last trade", () -> {
            synchronized (ids) {
                return !ids.isEmpty() && ids.getLast() == 200_101;
            }
        });

        assertEquals(LongStream.rangeClosed(1, 200_101).boxed().toList(), ids);
        assertFalse(gap.get());
    }

    // Quiet and dead connections

    @Test
    void aCutIsNoticedSoonWheneverItHappens() {
        silence = Duration.ofSeconds(8);
        quiet = Duration.ofMillis(300);
        answer = Duration.ofMillis(500);
        backoffMin = Duration.ofMillis(50);
        backoffMax = Duration.ofMillis(100);
        watch(A);

        // Most of the time is spent in pauses between reading, when the JDK loses the end of the stream.
        long id = 0;
        for (int cut = 1; cut <= 10; cut++) {
            for (int i = 0; i < 60; i++) {
                trade(A, ++id);
                sleep(5);
            }
            long start = System.nanoTime();
            binance.cutConnections();
            int expected = cut;
            listener.await("gap " + cut, () -> gaps().size() >= expected);
            long tookMs = (System.nanoTime() - start) / 1_000_000;
            // 800 ms, and time for a slow machine.
            assertTrue(tookMs < 3_000, "cut " + cut + " was noticed after " + tookMs + " ms");
            listener.awaitCovered(A, cut + 1);
        }
        assertEquals(10, gaps().size());
    }

    @Test
    void aConnectionThatLeavesThePingUnansweredIsReplaced() {
        silence = Duration.ofSeconds(30);
        quiet = Duration.ofMillis(300);
        answer = Duration.ofMillis(500);
        binance.pingEvery(NEVER);
        watch(A);
        trade(A, 1);
        listener.awaitTrade(A, 1);
        long lastMs = listener.calls(Traded.class).getLast().receivedMs();
        binance.goSilent();

        listener.await("gap", () -> !gaps().isEmpty());
        long tookMs = System.currentTimeMillis() - lastMs;
        listener.awaitCovered(A, 2);

        assertTrue(tookMs >= 790, "replaced after " + tookMs + " ms");
        assertEquals(1, binance.pingsOn(0));
        // From the last message on, not from when the ping went out. The clocks may differ by 1 ms.
        assertEquals(1, gaps().size());
        assertTrue(Math.abs(gaps().getFirst().fromMs() - lastMs) <= 1, gaps() + " after " + lastMs);
    }

    @Test
    void aQuietConnectionThatAnswersIsKept() {
        quiet = Duration.ofMillis(200);
        answer = Duration.ofMillis(1_800); // Must not put off the next ping once an answer has come.
        binance.pingEvery(NEVER);
        watch(A);

        sleep(3_000);

        int pings = binance.pingsOn(0);
        assertTrue(pings >= 3 && pings <= 15, pings + " pings");
        assertEquals(1, binance.connections());
        assertNothingLost();
    }

    @Test
    void aConnectionThatIsNotQuietIsNotPinged() {
        quiet = Duration.ofMillis(800);
        binance.pingEvery(NEVER);
        watch(A);

        for (int id = 1; id <= 50; id++) {
            trade(A, id);
            sleep(50);
        }
        assertEquals(0, binance.pingsOn(0));

        FakeBinance.await("ping", () -> binance.pingsOn(0) == 1);
        assertNothingLost();
    }

    // Limits and failures of Binance

    @Test
    void staysUnderTheMessageLimit() {
        pairsPerConnection = 1_024;
        messageInterval = Duration.ofMillis(300);
        silence = Duration.ofSeconds(10);
        binance.pingEvery(Duration.ofMillis(1_500));
        String[] symbols = IntStream.range(0, 1_024).mapToObj(i -> "P" + i + "USDT").toArray(String[]::new);
        list(symbols);
        start(listener);

        listener.await("coverage", () -> listener.calls(Covered.class).stream()
                .mapToInt(covered -> covered.pairs().size()).sum() == 1_024);

        List<Long> messages = binance.messagesOn(0);
        assertTrue(messages.size() >= 12, messages.size() + " messages"); // 11 requests, and pongs
        for (int i = 5; i < messages.size(); i++) {
            long spread = messages.get(i) - messages.get(i - 5);
            assertTrue(spread >= 1_000_000_000L, "6 messages in " + spread + " ns");
        }
        assertEquals(1, binance.connections());
    }

    @Test
    void backsOffWhileTheServerRefuses() {
        backoffMin = Duration.ofMillis(200);
        backoffMax = Duration.ofMillis(800);
        binance.refuseConnections(true);
        list(A);
        start(listener);

        FakeBinance.await("attempts", () -> binance.attempts().size() >= 5);
        binance.refuseConnections(false);
        listener.awaitCovered(A, 1);

        List<Long> attempts = binance.attempts();
        long[] least = {100, 200, 400, 400};
        for (int i = 0; i < least.length; i++) {
            long waited = (attempts.get(i + 1) - attempts.get(i)) / 1_000_000;
            assertTrue(waited >= least[i], "attempt " + (i + 2) + " after " + waited + " ms");
        }
        assertEquals(new Connected(0, false), listener.calls().getFirst());
        assertEquals(List.of(), gaps());
    }

    @Test
    void aServerThatNeverAnswersTheHandshakeIsTriedAgain() throws IOException {
        silence = Duration.ofMillis(300);
        List<Socket> accepted = new CopyOnWriteArrayList<>();
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getByName("localhost"))) {
            Thread accepting = new Thread(() -> {
                try {
                    while (true) {
                        accepted.add(mute.accept());
                    }
                } catch (IOException e) {
                    // The test is over.
                }
            });
            accepting.start();
            stream = URI.create("ws://localhost:" + mute.getLocalPort());
            list(A);
            start(listener);

            FakeBinance.await("third attempt", () -> accepted.size() >= 3);
            assertEquals(List.of(new Connected(0, false)), listener.calls());
        }
        for (Socket socket : accepted) {
            socket.close();
        }
    }

    @Test
    void everyConnectionIsReportedWhileItConnects() {
        pairsPerConnection = 1;
        silence = Duration.ofMinutes(1); // So that neither fails.
        binance.answerRequests(false);
        list(A, B);
        start(listener);

        listener.await("both connections", () -> listener.calls(Connected.class).size() == 2);
        assertEquals(Set.of(new Connected(0, false), new Connected(1, false)), Set.copyOf(listener.calls()));
    }

    @Test
    void aConnectionThatNeverAnswersRequestsIsTriedAgain() {
        silence = Duration.ofMillis(600); // The pings go on, so it is not silent.
        binance.answerRequests(false);
        list(A);
        start(listener);

        binance.awaitConnections(2);
        binance.answerRequests(true);
        listener.awaitCovered(A, 1);

        assertEquals(new Connected(0, false), listener.calls().getFirst());
    }

    @Test
    void keepsItsPairsWhenTheListFails() {
        watch(A);
        binance.failNextList(500, null);
        binance.failNextList(429, "1");
        int before = binance.listRequests().size();
        FakeBinance.await("failures", () -> binance.listRequests().size() >= before + 2);
        list();
        int empty = binance.listRequests().size();
        FakeBinance.await("empty lists", () -> binance.listRequests().size() >= empty + 3);

        trade(A, 1);
        listener.awaitTrade(A, 1);

        assertEquals(List.of(), listener.calls(Dropped.class));
        assertNothingLost();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void waitsAsLongAsTheRateLimitSays(boolean atTheStart) {
        if (atTheStart) {
            binance.failNextList(429, "2");
        }
        list(A);
        start(listener);
        if (!atTheStart) {
            listener.awaitCovered(A, 1);
            binance.failNextList(418, "2");
        }

        FakeBinance.await("pause", () -> longestPauseMs() >= 1_990);
        listener.awaitCovered(A, 1);
    }

    private long longestPauseMs() {
        List<Long> requests = binance.listRequests();
        return IntStream.range(1, requests.size())
                .mapToLong(i -> (requests.get(i) - requests.get(i - 1)) / 1_000_000).max().orElse(0);
    }

    @Test
    void retriesWhenTheFirstPairListFails() {
        refresh = Duration.ofHours(1); // The first list must not wait that long.
        binance.failNextList(500, null);
        binance.failNextList(503, null);

        watch(A);

        assertEquals(3, binance.listRequests().size());
    }

    @Test
    void aRefusedBatchDoesNotStopTheOthers() {
        String[] symbols = IntStream.range(0, 150).mapToObj(i -> "P" + i + "USDT").toArray(String[]::new);
        binance.refusePair("P7USDT", true);
        list(symbols);
        start(listener);

        listener.await("coverage", () -> covered().size() == 149);
        assertFalse(covered().contains("P7USDT"));

        binance.refusePair("P7USDT", false);
        listener.awaitCovered("P7USDT", 1);
        assertNothingLost();
        assertEquals(1, binance.connections());
    }

    private Set<String> covered() {
        return listener.calls(Covered.class).stream().flatMap(covered -> covered.pairs().stream())
                .map(Instrument::symbol).collect(Collectors.toSet());
    }

    // The listener

    @Test
    void aListenerThatBlocksIsNotSilence() {
        silence = Duration.ofMillis(500);
        quiet = Duration.ofMillis(300);
        answer = Duration.ofMillis(300);
        CountDownLatch release = new CountDownLatch(1);
        list(A);
        BlockingListener blocking = new BlockingListener(release);
        start(blocking);
        blocking.awaitCovered(A, 1);

        trade(A, 1);
        sleep(1_500);
        trade(A, 2);
        release.countDown();
        blocking.awaitTrade(A, 2);
        sleep(300);

        assertEquals(List.of(), blocking.calls(Gapped.class));
        assertEquals(1, binance.connections());
    }

    @Test
    void aListenerThatBlocksBetweenTwoMessagesIsNotSilence() {
        silence = Duration.ofMillis(500);
        quiet = Duration.ofMillis(300);
        answer = Duration.ofMillis(300);
        AtomicBoolean blocked = new AtomicBoolean();
        RecordingListener blocking = new RecordingListener() {
            @Override
            public void onDropped(int connection, Set<String> symbols) {
                blocked.set(true);
                sleep(1_500);
                super.onDropped(connection, symbols);
            }
        };
        list(A, B);
        start(blocking);
        blocking.awaitCovered(A, 1);
        blocking.awaitCovered(B, 1);

        // With a message every few ms, most of the time is spent in pauses between reading.
        long id = 0;
        for (; id < 50; id++) {
            trade(A, id + 1);
            sleep(5);
        }
        list(A);
        while (blocking.calls(Dropped.class).isEmpty()) {
            trade(A, ++id);
            sleep(5);
            assertTrue(id < 4_000, "nothing was dropped");
        }
        trade(A, ++id);
        blocking.awaitTrade(A, id);
        sleep(300);

        assertTrue(blocked.get());
        assertEquals(List.of(), blocking.calls(Gapped.class));
        assertEquals(1, binance.connections());
    }

    @Test
    void aListenerThatBlocksDuringARotationIsNoMissingAnswer() {
        silence = Duration.ofMillis(800);
        binance.delay(500);
        CountDownLatch release = new CountDownLatch(1);
        BlockingListener blocking = new BlockingListener(release);
        list(A, B);
        start(blocking);
        blocking.awaitCovered(B, 1);
        binance.announceShutdown();
        sleep(400);

        trade(A, 1); // Reaches the listener after our ping was sent and before its answer.
        FakeBinance.await("blocked listener", () -> blocking.blocked.get());
        sleep(1_500);
        release.countDown();
        FakeBinance.await("replacement", () -> binance.isClosed(0));
        trade(A, 2);
        blocking.awaitTrade(A, 2);

        assertEquals(List.of(), blocking.calls(Gapped.class));
        assertEquals(List.of(1L, 2L), blocking.ids(A));
        assertEquals(2, binance.connections());
    }

    @Test
    void aBlockedConnectionHoldsUpNeitherTheOthersNorClose() {
        pairsPerConnection = 1;
        CountDownLatch never = new CountDownLatch(1);
        BlockingListener blocking = new BlockingListener(never);
        list(A, B);
        start(blocking);
        blocking.awaitCovered(A, 1);
        blocking.awaitCovered(B, 1);
        trade(A, 1);
        FakeBinance.await("blocked listener", () -> blocking.blocked.get());

        // Messages, timers and list changes of the other connection go on.
        trade(B, 1);
        blocking.awaitTrade(B, 1);
        binance.cutConnections();
        blocking.awaitCovered(B, 2);

        long start = System.nanoTime();
        adapter.close();
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        int calls = blocking.calls(Call.class).size();
        never.countDown();
        sleep(300);

        assertTrue(tookMs < 5_000, "close took " + tookMs + " ms");
        assertEquals(calls, blocking.calls(Call.class).size());
    }

    @Test
    void nothingFollowsCloseEvenIfTheListenerIgnoresTheInterrupt() {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingListener stubborn = new RecordingListener() {
            @Override
            public void onGap(int connection, Gap gap) {
                super.onGap(connection, gap);
                blocked.countDown();
                while (release.getCount() > 0) {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        // Ignored on purpose.
                    }
                }
            }
        };
        list(A);
        start(stubborn);
        stubborn.awaitCovered(A, 1);
        trade(A, 1);
        trade(A, 3); // A gap, and then the trade, in one go.
        FakeBinance.await("gap", () -> blocked.getCount() == 0);

        long start = System.nanoTime();
        adapter.close();
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        release.countDown();
        sleep(300);

        assertTrue(tookMs < 8_000, "close took " + tookMs + " ms");
        assertEquals(List.of(1L), stubborn.ids(A));
    }

    @Test
    void aListenerThatFailsDoesNotBreakTheConnection() {
        RecordingListener failing = new RecordingListener() {
            @Override
            public void onTrade(int connection, Trade trade, long receivedMs) {
                super.onTrade(connection, trade, receivedMs);
                throw new IllegalStateException("expected by the test");
            }
        };
        list(A);
        start(failing);
        failing.awaitCovered(A, 1);

        trade(A, 1);
        trade(A, 2);
        failing.awaitTrade(A, 2);

        assertEquals(1, binance.connections());
    }

    @Test
    void aLostConnectionIsReportedAndReplacedWhateverTheListenerThrows() {
        RecordingListener failing = new RecordingListener() {
            @Override
            public void onConnection(ConnectionState state) {
                super.onConnection(state);
                throw new AssertionError("expected by the test");
            }
        };
        list(A);
        start(failing);
        failing.await("connection", () -> failing.calls(Connected.class).contains(new Connected(0, true)));

        binance.cutConnections();
        failing.awaitCovered(A, 2);

        assertEquals(1, failing.calls(Gapped.class).size());
    }

    @Test
    void aSecondCloseWaitsLikeTheFirst() throws InterruptedException {
        SlowListener slow = blockInATrade();
        Thread first = new Thread(adapter::close);
        first.start();
        sleep(200);
        releaseLater(slow);

        adapter.close();

        assertTrue(slow.returned.get(), "close returned while the listener was still busy");
        first.join();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInterruptDoesNotCutCloseShort(boolean first) throws InterruptedException {
        SlowListener slow = blockInATrade();
        Thread other = new Thread(adapter::close);
        if (!first) {
            other.start();
            sleep(100);
        }
        AtomicBoolean waited = new AtomicBoolean();
        AtomicBoolean stillInterrupted = new AtomicBoolean();
        Thread closing = new Thread(() -> {
            adapter.close();
            waited.set(slow.returned.get());
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        closing.start();
        sleep(100);
        closing.interrupt();
        releaseLater(slow);
        closing.join();

        assertTrue(waited.get(), "close returned while the listener was still busy");
        assertTrue(stillInterrupted.get());
        other.join();
    }

    @Test
    void aListenerMayCloseWhileAnotherCloseWaitsForIt() throws InterruptedException {
        CountDownLatch blocked = new CountDownLatch(1);
        AtomicLong tookMs = new AtomicLong(-1);
        list(A);
        start(new RecordingListener() {
            @Override
            public void onTrade(int connection, Trade trade, long receivedMs) {
                blocked.countDown();
                sleep(300);
                long start = System.nanoTime();
                adapter.close();
                tookMs.set((System.nanoTime() - start) / 1_000_000);
            }
        });
        binance.awaitSubscribed(A);
        sleep(100);
        trade(A, 1);
        blocked.await();

        adapter.close();

        assertTrue(tookMs.get() >= 0 && tookMs.get() < 300, "the listener's close took " + tookMs + " ms");
    }

    private SlowListener blockInATrade() {
        SlowListener slow = new SlowListener();
        list(A);
        start(slow);
        slow.awaitCovered(A, 1);
        trade(A, 1);
        slow.awaitTrade(A, 1);
        return slow;
    }

    /** Before close() would interrupt the listener. */
    private static void releaseLater(SlowListener slow) {
        new Thread(() -> {
            sleep(400);
            slow.release.countDown();
        }).start();
    }

    /** Stays in the first trade until released. */
    private static final class SlowListener extends RecordingListener {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean returned = new AtomicBoolean();

        @Override
        public void onTrade(int connection, Trade trade, long receivedMs) {
            super.onTrade(connection, trade, receivedMs);
            try {
                release.await();
                returned.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Blocks on the first trade of pair A, unless interrupted. */
    private static final class BlockingListener extends RecordingListener {
        final AtomicBoolean blocked = new AtomicBoolean();
        private final CountDownLatch release;

        BlockingListener(CountDownLatch release) {
            this.release = release;
        }

        @Override
        public void onTrade(int connection, Trade trade, long receivedMs) {
            super.onTrade(connection, trade, receivedMs);
            if (trade.symbol().equals(A) && blocked.compareAndSet(false, true)) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}

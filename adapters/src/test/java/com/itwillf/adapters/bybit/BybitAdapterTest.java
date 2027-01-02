package com.itwillf.adapters.bybit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBybit;
import com.itwillf.adapters.testing.RecordingListener;
import com.itwillf.adapters.testing.RecordingListener.Covered;
import com.itwillf.adapters.testing.RecordingListener.Gapped;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What is special about Bybit. The contract and the tests of the common code cover the rest. */
class BybitAdapterTest {

    private static final String A = "AAAUSDT";
    private static final String B = "BBBUSDT";

    private final FakeBybit bybit = new FakeBybit();
    private final RecordingListener listener = new RecordingListener();
    private final ExchangeAdapter adapter = bybit.adapter();

    @AfterEach
    void close() {
        adapter.close();
        bybit.close();
    }

    private void list(String... symbols) {
        bybit.list(Stream.of(symbols)
                .map(symbol -> new Instrument("bybit", symbol, symbol.replace("USDT", ""), "USDT"))
                .toArray(Instrument[]::new));
    }

    private void start(List<String> symbols) {
        list(symbols.toArray(String[]::new));
        adapter.start(listener);
    }

    private void watch(String... symbols) {
        start(List.of(symbols));
        Stream.of(symbols).forEach(symbol -> listener.awaitCovered(symbol, 1));
    }

    private void trade(String symbol, long id) {
        bybit.trade(symbol, 2.0, 3.0, Side.BUY, id);
    }

    private long coveredTimes(String symbol) {
        return listener.calls(Covered.class).stream()
                .filter(covered -> covered.pairs().stream().anyMatch(pair -> pair.symbol().equals(symbol))).count();
    }

    /** Bybit refuses a request as a whole. The others are asked for one by one after that. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRefusedPairDoesNotKeepTheOthersOut(boolean repeatIds) {
        bybit.repeatIds(repeatIds);
        List<String> symbols = IntStream.range(0, 25).mapToObj(i -> "P" + i + "USDT").toList();
        List<String> accepted = symbols.stream().filter(symbol -> !symbol.equals("P7USDT")).toList();
        bybit.refusePair("P7USDT", true);

        start(symbols);
        accepted.forEach(symbol -> listener.awaitCovered(symbol, 1));
        accepted.forEach(symbol -> trade(symbol, 1));
        accepted.forEach(symbol -> listener.awaitTrade(symbol, 1));
        assertEquals(0, coveredTimes("P7USDT"));

        // Also after a new connection, where the refused pair has a request of its own.
        bybit.cutConnections();
        accepted.forEach(symbol -> listener.awaitCovered(symbol, 2));
        assertEquals(0, coveredTimes("P7USDT"));

        bybit.refusePair("P7USDT", false);
        listener.awaitCovered("P7USDT", 1);
        assertEquals(2, bybit.connections());
    }

    /** Bybit does not answer a request for a pair that the connection still has. */
    @Test
    void aPairThatBybitDidNotLetGoOfIsCoveredOnANewConnection() {
        watch(A, B);
        bybit.refusePair(A, true); // So that the request to unsubscribe fails.
        list(B);
        FakeBybit.await("refusal", () -> bybit.refusalsOn(0) == 1);
        bybit.refusePair(A, false);

        list(A, B);

        listener.awaitCovered(A, 2);
        trade(A, 1);
        listener.awaitTrade(A, 1);
        assertEquals(2, bybit.connections());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBusyConnectionIsPinged(boolean repeatIds) {
        bybit.repeatIds(repeatIds);
        watch(A);

        long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        for (long id = 1; System.nanoTime() < end; id++) {
            trade(A, id);
            sleep(10);
        }

        int pings = bybit.pingsOn(0);
        assertTrue(pings >= 3 && pings <= 8, pings + " pings");
        assertEquals(1, bybit.connections());
        assertEquals(List.of(), listener.calls(Gapped.class));
    }

    @Test
    void aTradeThatCannotBeReadIsAGapForItsPairOnly() {
        watch(A, B);
        trade(A, 1);

        bybit.sendToAll(bybit.messageOf(A, 3, 2).replace("\"i\":\"4\"", "\"i\":null"));
        listener.awaitCovered(A, 2);
        trade(A, 5);
        listener.awaitTrade(A, 5);

        assertEquals(List.of(Set.of(A)),
                listener.calls(Gapped.class).stream().map(call -> call.gap().symbols()).toList());
        assertEquals(1, coveredTimes(B));
        assertEquals(List.of(1L, 5L), listener.ids(A));
    }

    @Test
    void aMessageOfAnotherKindIsNoGap() {
        watch(A);

        bybit.sendToAll("{\"op\":\"notice\",\"ret_msg\":\"maintenance\"}");
        bybit.sendToAll("{\"topic\":\"tickers." + A + "\",\"data\":{\"s\":\"" + A + "\"}}");
        trade(A, 1);
        listener.awaitTrade(A, 1);

        assertEquals(List.of(), listener.calls(Gapped.class));
    }

    /** 7 MB. They took 17 s when reading paused after every few pieces of 16 KB, and now take 1 s. */
    @Test
    void largeMessagesAreReadWithoutFallingBehind() {
        watch(A);
        List<String> messages = IntStream.range(0, 60)
                .mapToObj(i -> bybit.messageOf(A, 1_024, i * 1_024L + 1)).toList();

        long before = System.nanoTime();
        messages.forEach(bybit::sendToAll);
        listener.awaitTrade(A, 60 * 1_024);
        long tookMs = (System.nanoTime() - before) / 1_000_000;

        assertEquals(LongStream.rangeClosed(1, 60 * 1_024).boxed().toList(), listener.ids(A));
        assertTrue(tookMs < 8_000, tookMs + " ms");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}

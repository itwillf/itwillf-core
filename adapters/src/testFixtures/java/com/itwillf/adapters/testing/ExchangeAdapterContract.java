package com.itwillf.adapters.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.RecordingListener.Alive;
import com.itwillf.adapters.testing.RecordingListener.Call;
import com.itwillf.adapters.testing.RecordingListener.Connected;
import com.itwillf.adapters.testing.RecordingListener.Covered;
import com.itwillf.adapters.testing.RecordingListener.Dropped;
import com.itwillf.adapters.testing.RecordingListener.Gapped;
import com.itwillf.adapters.testing.RecordingListener.Traded;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What every exchange adapter must do. */
public abstract class ExchangeAdapterContract {

    private static final String A = "AAAUSDT";
    private static final String B = "BBBUSDT";

    private final RecordingListener listener = new RecordingListener();
    private FakeExchange exchange;
    private ExchangeAdapter adapter;

    /** A new server. The test closes it. */
    protected abstract FakeExchange exchange();

    /** What the exchange's candle says of a minute that had these trades. */
    protected Bar asCandle(Bar traded) {
        return traded;
    }

    @BeforeEach
    void open() {
        exchange = exchange();
        adapter = exchange.adapter();
    }

    @AfterEach
    void close() {
        adapter.close();
        exchange.close();
    }

    private Instrument pair(String symbol) {
        return new Instrument(adapter.exchange(), symbol, symbol.replace("USDT", ""), "USDT");
    }

    /** Starts the adapter and waits until these pairs are covered. */
    private void watch(String... symbols) {
        exchange.list(List.of(symbols).stream().map(this::pair).toArray(Instrument[]::new));
        adapter.start(listener);
        for (String symbol : symbols) {
            listener.awaitCovered(symbol, 1);
        }
    }

    private void trade(String symbol, long id) {
        exchange.trade(symbol, 2.0, 3.0, Side.BUY, id);
    }

    @Test
    void deliversTradesWithSideAndTime() {
        watch(A);

        long before = System.currentTimeMillis();
        exchange.trade(A, 1.25, 40.0, Side.BUY, 1);
        exchange.trade(A, 1.5, 0.5, Side.SELL, 2);
        listener.awaitTrade(A, 2);
        long after = System.currentTimeMillis();

        List<Traded> trades = listener.calls(Traded.class);
        assertEquals(2, trades.size());
        for (Traded traded : trades) {
            assertTrue(before <= traded.trade().timeMs() && traded.trade().timeMs() <= traded.receivedMs()
                    && traded.receivedMs() <= after, traded.toString());
        }
        assertEquals(new Trade(adapter.exchange(), A, 1.25, 40.0, Side.BUY,
                trades.get(0).trade().timeMs(), 1), trades.get(0).trade());
        assertEquals(new Trade(adapter.exchange(), A, 1.5, 0.5, Side.SELL,
                trades.get(1).trade().timeMs(), 2), trades.get(1).trade());
    }

    @Test
    void coversAPairBeforeItsFirstTrade() {
        long before = System.currentTimeMillis();
        exchange.list(pair(A));
        adapter.start(listener);
        exchange.awaitSubscribed(A);
        trade(A, 1);
        listener.awaitTrade(A, 1);

        List<Call> calls = listener.calls().stream().filter(call -> !(call instanceof Connected)).toList();
        Covered covered = (Covered) calls.get(0);
        assertEquals(Set.of(pair(A)), covered.pairs());
        assertTrue(before <= covered.fromMs() && covered.fromMs() <= System.currentTimeMillis());
        assertTrue(calls.get(1) instanceof Traded, calls.toString());
    }

    /** Or nobody could tell a slow connection from one that does not exist. */
    @Test
    void aConnectionIsDownBeforeItIsUp() {
        watch(A);
        listener.await("connection", () -> listener.calls(Connected.class).size() >= 2);

        assertEquals(new Connected(0, false), listener.calls().getFirst());
        assertEquals(List.of(new Connected(0, false), new Connected(0, true)), listener.calls(Connected.class));
    }

    @Test
    void handlesNonAsciiSymbols() {
        String symbol = "币安人生USDT";
        watch(symbol, A);

        trade(symbol, 1);
        listener.awaitTrade(symbol, 1);
    }

    @Test
    void dropsDuplicates() {
        watch(A);

        trade(A, 1);
        exchange.repeatLast(A);
        trade(A, 2);
        exchange.repeatLast(A);
        trade(A, 3);
        listener.awaitTrade(A, 3);

        assertEquals(List.of(1L, 2L, 3L), listener.ids(A));
        assertEquals(List.of(), listener.calls(Gapped.class));
    }

    @Test
    void aLostConnectionIsAnOpenGapAndThenCoveredAgain() {
        watch(A, B);
        trade(A, 1);
        listener.awaitTrade(A, 1);

        exchange.cutConnections();

        assertLostAndFound();
    }

    @Test
    void aSilentConnectionIsTreatedAsLost() {
        watch(A, B);
        trade(A, 1);
        listener.awaitTrade(A, 1);

        exchange.goSilent();

        assertLostAndFound();
    }

    /** Pairs A and B were covered on one connection, and A had trade 1. */
    private void assertLostAndFound() {
        listener.await("connection up again", () -> listener.calls(Connected.class).size() >= 4);
        trade(A, 9);
        listener.awaitTrade(A, 9);

        List<Call> calls = listener.calls().stream()
                .dropWhile(call -> !call.equals(new Connected(0, true))).skip(1)
                .dropWhile(call -> call instanceof Traded).toList();
        assertEquals(new Connected(0, false), calls.get(0));
        Gap gap = ((Gapped) calls.get(1)).gap();
        assertEquals(Set.of(A, B), gap.symbols());
        assertEquals(Gap.OPEN, gap.toMs());
        assertEquals(lastReceivedBefore(calls.get(0)), gap.fromMs());
        Set<Instrument> covered = new HashSet<>();
        int next = 2;
        for (; calls.get(next) instanceof Covered again; next++) {
            assertTrue(again.fromMs() >= gap.fromMs(), again + " after " + gap);
            covered.addAll(again.pairs());
        }
        assertEquals(Set.of(pair(A), pair(B)), covered);
        assertEquals(new Connected(0, true), calls.get(next));
        // The jump from 1 to 9 is inside the open gap.
        assertEquals(9, ((Traded) calls.get(next + 1)).trade().id());
        assertEquals(next + 2, calls.size(), calls.toString());
    }

    private long lastReceivedBefore(Call end) {
        long receivedMs = 0;
        for (Call call : listener.calls(Call.class)) {
            if (call == end) { // An equal one came at the start.
                break;
            } else if (call instanceof Alive alive) {
                receivedMs = alive.receivedMs();
            } else if (call instanceof Traded traded) {
                receivedMs = traded.receivedMs();
            }
        }
        return receivedMs;
    }

    @Test
    void picksUpANewListingWithoutReconnecting() {
        watch(A);

        exchange.list(pair(A), pair(B));
        listener.awaitCovered(B, 1);
        trade(A, 1);
        trade(B, 1);
        listener.awaitTrade(A, 1);
        listener.awaitTrade(B, 1);

        assertEquals(List.of(new Connected(0, false), new Connected(0, true)), listener.calls(Connected.class));
        assertEquals(List.of(), listener.calls(Gapped.class));
        assertEquals(2, listener.calls(Covered.class).size(), "A was covered once");
    }

    @Test
    void stopsWatchingADelistedPair() {
        watch(A, B);

        exchange.list(pair(A));
        listener.await("dropped pair", () -> !listener.calls(Dropped.class).isEmpty());
        trade(B, 1);
        trade(A, 1);
        listener.awaitTrade(A, 1);

        assertEquals(List.of(new Dropped(0, Set.of(B))), listener.calls(Dropped.class));
        assertEquals(List.of(), listener.ids(B));
        assertEquals(List.of(), listener.calls(Gapped.class));
    }

    @Test
    void candlesMatchTheTradesOfTheMinute() throws Exception {
        exchange.list(pair(A));
        long leftMs = 60_000 - System.currentTimeMillis() % 60_000;
        if (leftMs < 5_000) {
            Thread.sleep(leftMs); // So that the trades fall into one minute.
        }
        long fromMs = System.currentTimeMillis() / 60_000 * 60_000;
        exchange.trade(A, 2.0, 3.0, Side.BUY, 1);
        exchange.trade(A, 2.5, 4.0, Side.SELL, 2);
        exchange.trade(A, 1.5, 2.0, Side.BUY, 3);
        long toMs = System.currentTimeMillis() / 60_000 * 60_000 + 60_000;

        Candles candles = adapter.candles(pair(A), fromMs, toMs);

        assertEquals(pair(A), candles.pair());
        assertTrue(candles.minutes().keySet().stream()
                .allMatch(start -> start % 60_000 == 0 && start >= fromMs && start < toMs), candles.toString());
        assertEquals(asCandle(new Bar(2.0, 2.5, 1.5, 1.5, 9.0, 10.0, 3)),
                candles.minutes().values().stream().reduce(Bar.NONE, Bar::then));
        assertEquals(OptionalLong.of(candles.minutes().firstKey()), adapter.firstTradedMs(pair(A)));
        assertEquals(Map.of(), adapter.candles(pair(A), fromMs - 60_000, fromMs).minutes());
        assertEquals(OptionalLong.empty(), adapter.firstTradedMs(pair(B)));
    }

    @Test
    void closeBreaksOffACandleRequest() throws Exception {
        exchange.holdCandles();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread asking = new Thread(() -> thrown.set(assertThrows(Throwable.class,
                () -> adapter.candles(pair(A), 0, 60_000))));
        asking.start();
        exchange.awaitCandleRequest();

        adapter.close();
        asking.join(5_000);

        assertFalse(asking.isAlive());
        assertTrue(thrown.get() instanceof IOException || thrown.get() instanceof InterruptedException,
                String.valueOf(thrown.get()));
    }

    @Test
    void closeStopsEverything() throws Exception {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        ExchangeAdapter closing = exchange.adapter();
        exchange.list(pair(A));
        closing.start(listener);
        listener.awaitCovered(A, 1);
        Thread trading = new Thread(() -> {
            for (long id = 1; !Thread.interrupted(); id++) {
                trade(A, id);
            }
        });
        trading.start();
        listener.awaitTrade(A, 1);

        closing.close();
        int calls = listener.calls(Call.class).size();
        Thread.sleep(300);
        trading.interrupt();
        trading.join();

        assertEquals(calls, listener.calls(Call.class).size());
        listener.await("end of the adapter's threads", () -> threadsOf(adapter.exchange(), before).isEmpty());
        closing.close(); // Again, without harm.
    }

    /** New threads named after the exchange, or belonging to a JDK HTTP client. */
    private static List<String> threadsOf(String exchange, Set<Thread> before) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> !before.contains(thread) && thread.isAlive())
                .map(Thread::getName)
                .filter(name -> name.startsWith(exchange) || name.startsWith("HttpClient"))
                .toList();
    }
}

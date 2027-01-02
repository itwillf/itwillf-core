package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarSink;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Holds the loop up by starting it only once the queue is full. */
@ExtendWith(OutputCaptureExtension.class)
class MarketLoopTest {

    private static final long MINUTE = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli();
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(MINUTE), ZoneOffset.UTC);
    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Instrument ETH = new Instrument("binance", "ETHUSDT", "ETH", "USDT");
    private static final Instrument SOL = new Instrument("binance", "SOLUSDT", "SOL", "USDT");
    private static final Instrument BYBIT_BTC = new Instrument("bybit", "BTCUSDT", "BTC", "USDT");

    private final BlockingQueue<BarChunk> chunks = new LinkedBlockingQueue<>();
    private MarketLoop loop = loop(10, chunks::add);
    private long handled;

    private static MarketLoop loop(int queueSize, Consumer<BarChunk> done) {
        return loop(queueSize, new Watch(), done);
    }

    private static MarketLoop loop(int queueSize, BarSink watch, Consumer<BarChunk> done) {
        return new MarketLoop(List.of("binance", "bybit"), queueSize, watch, done, CLOCK);
    }

    private MarketListener feed() {
        return loop.feed("binance");
    }

    @AfterEach
    void closeLoop() {
        loop.close();
    }

    @Test
    void aFullQueueIsAGapNotASilentLoss() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC, ETH), MINUTE);
        // 9 fit behind the coverage, up to 10.0 s. The other 41 are lost, from 10.5 to 30.5 s.
        for (int i = 0; i < 50; i++) {
            trade(0, BTC, 6_000 + i * 500);
        }
        assertEquals(41, loop.takeCounts("binance").lost());
        loop.start();
        awaitTrades(9);
        trade(0, BTC, 45_000);
        awaitTrades(10);

        BarChunk minute = finishMinute(0);

        assertEquals(8, minute.bar(BTC, 0).trades());
        assertEquals(Bar.NONE, minute.bar(ETH, 0));
        for (int bar = 1; bar <= 3; bar++) {
            assertNull(minute.bar(BTC, bar), "bar " + bar);
            assertNull(minute.bar(ETH, bar), "bar " + bar);
        }
        assertEquals(1, minute.bar(BTC, 4).trades());
        assertEquals(Bar.NONE, minute.bar(ETH, 4));
        assertEquals(Bar.NONE, minute.bar(BTC, 5));
    }

    @Test
    void aLossOnOneConnectionLeavesTheOthersKnown() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onCovered(1, Set.of(SOL), MINUTE);
        for (int i = 0; i < 9; i++) {
            trade(0, BTC, 5_000);
        }
        loop.start();
        awaitTrades(8);
        aliveUntilHandled(1);

        BarChunk minute = finishMinute(0);

        assertNull(minute.bar(BTC, 0));
        assertEquals(Bar.NONE, minute.bar(SOL, 0));
        assertEquals(Bar.NONE, minute.bar(BTC, 1));
    }

    /** No message follows that could carry the loss, and its second was delivered long ago. */
    @Test
    void aLossRightBeforeTheCloseCounts() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 9; i++) {
            feed().onAlive(0, MINUTE + 50_000);
        }
        trade(0, BTC, 5_000);
        loop.start();
        loop.close();

        BarChunk minute = chunks.poll(5, TimeUnit.SECONDS);
        assertNull(minute.bar(BTC, 0));
        assertEquals(Bar.NONE, minute.bar(BTC, 1));
    }

    @Test
    void aLostTradeFromTheFutureBlanksOnlyTheSecondItCameIn() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 9; i++) {
            feed().onAlive(0, MINUTE);
        }
        feed().onTrade(0, trade(BTC, MINUTE + Duration.ofDays(9_000).toMillis()), MINUTE + 15_000);
        loop.start();

        BarChunk minute = finishMinute(0);

        assertEquals(Bar.NONE, minute.bar(BTC, 0));
        assertNull(minute.bar(BTC, 1));
        assertEquals(Bar.NONE, minute.bar(BTC, 2));
    }

    @Test
    void aSkippedSignOfLifeIsNoGap() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 50; i++) {
            feed().onAlive(0, MINUTE + i * 1_000);
        }
        loop.start();

        BarChunk minute = finishMinute(0);

        for (int bar = 0; bar < 6; bar++) {
            assertEquals(Bar.NONE, minute.bar(BTC, bar), "bar " + bar);
        }
        assertEquals(0, loop.takeCounts("binance").gaps());
    }

    @Test
    void coverageAndGapsAreNeverDropped() throws InterruptedException {
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 9; i++) {
            feed().onAlive(0, MINUTE);
        }
        Thread adapter = Thread.ofPlatform().start(() -> {
            feed().onGap(0, new Gap("binance", Set.of("BTCUSDT"), MINUTE + 25_000, MINUTE + 26_000));
            feed().onCovered(0, Set.of(ETH), MINUTE + 5_000);
        });
        adapter.join(300);
        assertTrue(adapter.isAlive(), "it did not wait");
        adapter.interrupt(); // as the adapter does when it closes
        adapter.join(300);
        assertTrue(adapter.isAlive(), "an interrupt made it give up");

        loop.start();
        adapter.join(5_000);
        assertFalse(adapter.isAlive());

        BarChunk minute = finishMinute(0);
        assertEquals(Bar.NONE, minute.bar(BTC, 1));
        assertNull(minute.bar(BTC, 2));
        assertNull(minute.bar(ETH, 0));
        assertEquals(Bar.NONE, minute.bar(ETH, 1));
        assertEquals(1, loop.takeCounts("binance").gaps());
    }

    @Test
    void anErrorInOneMessageDoesNotStopTheLoop() throws InterruptedException {
        loop = loop(1_000, chunk -> {
            if (chunk.startMs() == MINUTE) {
                throw new IllegalStateException("made up by the test");
            }
            chunks.add(chunk);
        });
        loop.start();
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onAlive(0, MINUTE + 95_000);
        trade(0, BTC, 95_000);
        feed().onAlive(0, MINUTE + 155_000);

        BarChunk second = chunks.poll(5, TimeUnit.SECONDS);
        assertEquals(MINUTE + 60_000, second.startMs());
        assertEquals(1, second.bar(BTC, 3).trades());
    }

    @Test
    void closingHandlesWhatIsQueued() throws InterruptedException {
        loop = loop(1_000, chunks::add);
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 100; i++) {
            trade(0, BTC, i * 100);
        }
        feed().onAlive(0, MINUTE + 12_000);
        loop.start();
        loop.close();
        trade(0, BTC, 13_000); // ignored, and does not block

        assertEquals(100, chunks.poll().bar(BTC, 0).trades());
        assertNull(chunks.poll());
    }

    @Test
    void countsSinceTheLastReport() throws InterruptedException {
        loop = loop(1_000, chunks::add);
        feed().onCovered(0, Set.of(BTC, ETH), MINUTE);
        feed().onCovered(1, Set.of(SOL), MINUTE);
        for (int i = 0; i < 5; i++) {
            feed().onTrade(0, trade(BTC, MINUTE + 1_000), MINUTE + 1_200);
        }
        feed().onTrade(1, trade(SOL, MINUTE + 2_000), MINUTE + 2_700);
        feed().onAlive(0, MINUTE + 10_000);
        feed().onTrade(0, trade(BTC, MINUTE + 1_000), MINUTE + 10_000);
        loop.start();
        Thread.sleep(600); // more than two rounds of 200 ms

        MarketLoop.Counts counts = loop.takeCounts("binance");
        assertEquals(3, counts.pairs());
        assertEquals(7, counts.trades());
        assertEquals(5, counts.tradesPerSecondPeak());
        assertEquals(700, counts.delayMs());
        assertEquals(1, counts.late());
        assertEquals(10, counts.queueMax());

        MarketLoop.Counts next = loop.takeCounts("binance");
        assertEquals(3, next.pairs());
        assertEquals(0, next.trades() + next.tradesPerSecondPeak() + next.late() + next.queueMax());
    }

    @Test
    void logsAConnectionThatRunsBehindOnceAndWhenItHasCaughtUp(CapturedOutput output)
            throws InterruptedException {
        loop.start();
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onCovered(1, Set.of(SOL), MINUTE);
        feed().onTrade(0, trade(BTC, MINUTE + 1_000), MINUTE + 1_200);
        feed().onTrade(1, trade(SOL, MINUTE + 1_000), MINUTE + 9_000);
        Thread.sleep(500); // two rounds of 200 ms
        feed().onTrade(1, trade(SOL, MINUTE + 30_000), MINUTE + 30_100);
        Thread.sleep(300);

        assertEquals(1, output.toString().split("Connection 1 to binance runs 8000 ms behind", -1).length - 1);
        assertTrue(output.toString().contains(
                "Connection 1 to binance has caught up. It ran up to 8000 ms behind"));
        assertFalse(output.toString().contains("Connection 0 to binance runs"));
    }

    @Test
    void theWatchSeesEverySecondEvenIfItsMinuteCannotBeHandedOver() throws InterruptedException {
        Watch watch = new Watch();
        loop = loop(1_000, watch, chunk -> {
            throw new IllegalStateException("made up by the test");
        });
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onAlive(0, MINUTE + 100_500);
        feed().onGap(0, new Gap("binance", Set.of("BTCUSDT"), MINUTE + 99_000, MINUTE + 99_000));
        loop.start();
        loop.close();

        // The minute was finished by second 89, and an error ends the work on its message.
        assertEquals(90, watch.seconds.size());
        assertEquals(MINUTE + 89_000, watch.seconds.getLast());
        assertEquals(1, watch.threads.size());
    }

    @Test
    void theWatchHearsOfCorrections() {
        Watch watch = new Watch();
        loop = loop(1_000, watch, chunks::add);
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onAlive(0, MINUTE + 10_500);
        feed().onGap(0, new Gap("binance", Set.of("BTCUSDT"), MINUTE + 5_000, MINUTE + 5_000));
        loop.start();
        loop.close();

        assertEquals(List.of(MINUTE + 5_000), watch.unknown);
    }

    @Test
    void executeRunsOnTheLoopInOrderAndWaitsForRoom() throws InterruptedException {
        Watch watch = new Watch();
        loop = loop(10, watch, chunks::add);
        feed().onCovered(0, Set.of(BTC), MINUTE);
        for (int i = 0; i < 9; i++) {
            feed().onAlive(0, MINUTE + 1_500);
        }
        Set<Thread> threads = new HashSet<>();
        Thread caller = Thread.ofPlatform().start(() -> loop.execute("binance", () -> {
            assertEquals(1, watch.seconds.size());
            threads.add(Thread.currentThread());
        }));
        caller.join(300);
        assertTrue(caller.isAlive(), "it did not wait");
        loop.start();
        caller.join(5_000);
        loop.close();
        loop.execute("binance", () -> threads.add(null));

        assertEquals(watch.threads, threads);
    }

    @Test
    void knowsWhichPairsAreDelivered() {
        loop = loop(1_000, chunks::add);
        feed().onCovered(0, Set.of(BTC), MINUTE);
        feed().onAlive(0, MINUTE + 1_500);
        feed().onCovered(0, Set.of(ETH), MINUTE + 1_000);
        feed().onConnection(new ConnectionState("binance", 0, true));
        feed().onAlive(0, MINUTE + 1_600);
        CompletableFuture<Boolean> early = new CompletableFuture<>();
        loop.execute("binance", () -> early.complete(loop.coverage("binance").isComplete()));
        feed().onAlive(0, MINUTE + 2_500);
        loop.start();
        loop.close();

        assertFalse(early.join());
        assertTrue(loop.coverage("binance").isComplete());
        assertEquals(Set.of(BTC, ETH), loop.coverage("binance").pairs());
    }

    @Test
    void aFloodOnOneExchangeLosesNothingOfTheOther() throws InterruptedException {
        loop = loop(100_000, chunks::add);
        feed().onCovered(0, Set.of(BTC), MINUTE);
        loop.feed("bybit").onCovered(0, Set.of(BYBIT_BTC), MINUTE);
        for (int i = 0; i < 300_000; i++) {
            trade(0, BTC, 5_000);
        }
        for (int i = 0; i < 100; i++) {
            loop.feed("bybit").onTrade(0, trade(BYBIT_BTC, MINUTE + 5_000), MINUTE + 5_000);
        }
        loop.feed("bybit").onAlive(0, MINUTE + 12_000);
        loop.start();
        loop.close();

        MarketLoop.Counts flooded = loop.takeCounts("binance");
        assertEquals(200_001, flooded.lost());
        assertEquals(99_999, flooded.trades());
        MarketLoop.Counts other = loop.takeCounts("bybit");
        assertEquals(0, other.lost());
        assertEquals(0, other.gaps());
        assertEquals(100, other.trades());
        BarChunk minute = chunks.stream().filter(chunk -> chunk.exchange().equals("bybit")).findFirst().orElseThrow();
        assertEquals(100, minute.bar(BYBIT_BTC, 0).trades());
    }

    @Test
    void theExchangesTakeTurns() {
        loop = loop(100_000, chunks::add);
        for (int i = 0; i < 50_000; i++) {
            feed().onAlive(0, MINUTE);
        }
        List<String> order = new CopyOnWriteArrayList<>();
        loop.execute("binance", () -> order.add("binance"));
        loop.feed("bybit").onAlive(0, MINUTE);
        loop.execute("bybit", () -> order.add("bybit"));
        loop.start();
        loop.close();

        assertEquals(List.of("bybit", "binance"), order);
    }

    @Test
    void anErrorOnOneExchangeDoesNotStopTheOther() {
        Watch seen = new Watch();
        loop = loop(1_000, new BarSink() {
            @Override
            public void closed(ClosedSecond second) {
                if (second.exchange().equals("binance")) {
                    throw new AssertionError("made up by the test");
                }
                seen.closed(second);
            }

            @Override
            public void unknown(Instrument pair, long startMs) {
            }
        }, chunks::add);
        loop.start();
        feed().onCovered(0, Set.of(BTC), MINUTE);
        loop.feed("bybit").onCovered(0, Set.of(BYBIT_BTC), MINUTE);
        for (int second = 1; second <= 5; second++) {
            feed().onAlive(0, MINUTE + second * 1_000 + 500);
            loop.feed("bybit").onAlive(0, MINUTE + second * 1_000 + 500);
        }
        loop.close();

        assertEquals(5, seen.seconds.size());
    }

    @Test
    void countsEachExchangeOnItsOwn() throws InterruptedException {
        loop = loop(1_000, chunks::add);
        feed().onCovered(0, Set.of(BTC, ETH), MINUTE);
        loop.feed("bybit").onCovered(0, Set.of(BYBIT_BTC), MINUTE);
        loop.feed("bybit").onTrade(0, trade(BYBIT_BTC, MINUTE + 1_000), MINUTE + 1_300);
        loop.start();
        Thread.sleep(600); // more than two rounds of 200 ms

        MarketLoop.Counts binance = loop.takeCounts("binance");
        assertEquals(2, binance.pairs());
        assertEquals(0, binance.trades());
        assertEquals(-1, binance.delayMs());
        MarketLoop.Counts bybit = loop.takeCounts("bybit");
        assertEquals(1, bybit.pairs());
        assertEquals(1, bybit.trades());
        assertEquals(300, bybit.delayMs());
        assertEquals(2, bybit.queueMax());
        assertEquals(Set.of(), loop.coverage("bybit").pairs(), "no second has closed");
    }

    /** Whichever exchange it is of. */
    @Test
    void aMessageWakesALoopThatSleeps() throws Exception {
        loop.start();
        List<Long> tookMicros = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Thread.sleep(40); // more than the moment in which it lets messages gather
            CompletableFuture<Long> handled = new CompletableFuture<>();
            long sentAt = System.nanoTime();
            loop.execute(i % 2 == 0 ? "bybit" : "binance", () -> handled.complete(System.nanoTime()));
            tookMicros.add((handled.get(5, TimeUnit.SECONDS) - sentAt) / 1_000);
        }

        // Without that, half of them would take more than 10 ms.
        assertTrue(tookMicros.stream().sorted().toList().get(10) < 5_000, tookMicros + " microseconds");
    }

    @Test
    void doesNotSpinWithoutMessages() throws InterruptedException {
        loop.start();
        Thread thread = Thread.getAllStackTraces().keySet().stream()
                .filter(each -> each.getName().equals("market-loop") && each.isAlive()).findFirst().orElseThrow();
        thread.interrupt(); // Must not keep it awake.
        Thread.sleep(300);
        ThreadMXBean cpu = ManagementFactory.getThreadMXBean();
        long before = cpu.getThreadCpuTime(thread.threadId());
        Thread.sleep(1_000);

        long tookMs = (cpu.getThreadCpuTime(thread.threadId()) - before) / 1_000_000;
        assertTrue(tookMs < 100, tookMs + " ms of CPU in a second");
    }

    /** Remembers what it was told. */
    private static final class Watch implements BarSink {

        final List<Long> seconds = new CopyOnWriteArrayList<>();
        final List<Long> unknown = new CopyOnWriteArrayList<>();
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();

        @Override
        public void closed(ClosedSecond second) {
            seconds.add(second.startMs());
            threads.add(Thread.currentThread());
        }

        @Override
        public void unknown(Instrument pair, long startMs) {
            unknown.add(startMs);
        }
    }

    private void trade(int connection, Instrument pair, long offsetMs) {
        feed().onTrade(connection, trade(pair, MINUTE + offsetMs), MINUTE + offsetMs);
    }

    private static Trade trade(Instrument pair, long timeMs) {
        return new Trade(pair.exchange(), pair.symbol(), 100, 1, Side.BUY, timeMs, 1);
    }

    private void awaitTrades(long count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (handled < count) {
            assertTrue(System.nanoTime() < deadline, "only " + handled + " trades handled");
            handled += loop.takeCounts("binance").trades();
            Thread.sleep(5);
        }
    }

    private void aliveUntilHandled(int connection) throws InterruptedException {
        for (int i = 0; i < 5; i++) {
            feed().onAlive(connection, MINUTE + 95_000);
            Thread.sleep(20);
        }
    }

    /** Moves the connection on until the minute is handed over. */
    private BarChunk finishMinute(int connection) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            feed().onAlive(connection, MINUTE + 95_000);
            BarChunk chunk = chunks.poll(50, TimeUnit.MILLISECONDS);
            if (chunk != null) {
                assertEquals(MINUTE, chunk.startMs());
                return chunk;
            }
        }
        throw new AssertionError("the minute was never handed over");
    }
}

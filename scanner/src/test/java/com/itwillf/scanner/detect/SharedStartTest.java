package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.coin.CoinLink;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SharedStartTest {

    private static final Resumed STORED = new Resumed(List.of(),
            List.of(new CoinLink("BTC", "binance", "bybit", Instant.EPOCH, 1, 1)));

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @AfterEach
    void stop() {
        threads.shutdownNow();
    }

    @Test
    void theSecondBeginsOnceTheFirstHasResumed() throws Exception {
        SharedStart start = start(Duration.ofSeconds(60), this::takeover);
        Future<?> binance = begin(start, "binance", 300);
        Thread.sleep(200);
        assertEquals(List.of(), calls, "Bybit is missing");

        begin(start, "bybit", 0).get(5, TimeUnit.SECONDS);
        binance.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("takeover", "binance resumes 1", "binance is done", "bybit resumes 0", "bybit is done"),
                calls);
    }

    @Test
    void oneThatIsNeverPreparedHoldsUpTheOtherForAWhileOnly() throws Exception {
        SharedStart start = start(Duration.ofMillis(500), this::takeover);
        long startedAt = System.nanoTime();
        begin(start, "bybit", 0).get(5, TimeUnit.SECONDS);
        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(tookMs >= 500 && tookMs < 1_500, tookMs + " ms");

        // It comes late, and does not wait or take over again.
        begin(start, "binance", 0).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("takeover", "bybit resumes 1", "bybit is done", "binance resumes 0", "binance is done"),
                calls);
    }

    @Test
    void oneExchangeDoesNotWait() throws Exception {
        SharedStart start = new SharedStart(Set.of("binance"), Duration.ofSeconds(60), this::takeover);
        begin(start, "binance", 0).get(5, TimeUnit.SECONDS);
        assertEquals("takeover", calls.getFirst());
    }

    /** The one that failed may not come back soon, for example if its connections are gone. */
    @Test
    void anotherOneTakesOverIfTheFirstFails() throws Exception {
        SharedStart start = start(Duration.ofMillis(300), new Supplier<>() {
            private boolean failed;

            @Override
            public Resumed get() {
                if (!failed) {
                    failed = true;
                    throw new IllegalStateException("made up by the test");
                }
                return takeover();
            }
        });
        Future<?> binance = begin(start, "binance", 0);
        Thread.sleep(50);
        Future<?> bybit = begin(start, "bybit", 0);
        assertThrows(Exception.class, () -> binance.get(5, TimeUnit.SECONDS));
        bybit.get(5, TimeUnit.SECONDS);
        assertEquals("bybit resumes 1", calls.get(1));

        begin(start, "binance", 0).get(5, TimeUnit.SECONDS);
        assertEquals("binance resumes 0", calls.get(3));
    }

    @Test
    void nobodyGetsTheEventsAgainIfTheDetectionFails() throws Exception {
        SharedStart start = start(Duration.ZERO, this::takeover);
        Future<?> binance = threads.submit(() -> {
            start.begin("binance", resumed -> {
                throw new IllegalStateException("made up by the test");
            });
            return null;
        });
        assertThrows(Exception.class, () -> binance.get(5, TimeUnit.SECONDS));

        begin(start, "bybit", 0).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("takeover", "bybit resumes 0", "bybit is done"), calls);
    }

    @Test
    void anInterruptEndsTheWaiting() throws Exception {
        SharedStart start = start(Duration.ofSeconds(60), this::takeover);
        Thread waiting = Thread.ofPlatform().start(() ->
                assertThrows(InterruptedException.class, () -> start.begin("binance", resumed -> { })));
        Thread.sleep(100);
        waiting.interrupt();
        assertTrue(waiting.join(Duration.ofSeconds(5)));
        assertFalse(calls.contains("takeover"));
    }

    private static SharedStart start(Duration patience, Supplier<Resumed> takeover) {
        return new SharedStart(Set.of("binance", "bybit"), patience, takeover);
    }

    private Resumed takeover() {
        calls.add("takeover");
        return STORED;
    }

    private Future<?> begin(SharedStart start, String exchange, long resumingMs) {
        return threads.submit(() -> {
            start.begin(exchange, resumed -> {
                calls.add(exchange + " resumes " + resumed.links().size());
                try {
                    Thread.sleep(resumingMs);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                calls.add(exchange + " is done");
            });
            return null;
        });
    }
}

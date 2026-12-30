package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.StoreException;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WarmUpTest {

    private static final long MINUTE = 60_000;
    private static final long HOUR = 60 * MINUTE;
    private static final long NOW = Instant.parse("2026-12-28T10:30:20Z").toEpochMilli();
    /** The current minute is not over. */
    private static final long UNTIL = NOW - NOW % MINUTE;
    /** The hour in which the past 24 h 15 min begin. */
    private static final long FROM = Instant.parse("2026-12-27T10:00:00Z").toEpochMilli();
    private static final Instrument BTC = pair("BTC");
    private static final Instrument ETH = pair("ETH");
    private static final Instrument NEW = pair("NEW");
    private static final Bar BAR = new Bar(1, 1, 1, 1, 5, 5, 3);

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 2);
    private final BarStore store = new BarStore(pool);
    private final Exchange exchange = new Exchange();
    private final Target target = new Target();
    private final Coverage coverage = new Coverage();
    private final ExecutorService loop = Executors.newSingleThreadExecutor();
    private final AtomicInteger failingTakeovers = new AtomicInteger();
    private WarmUp warmUp;

    @BeforeEach
    void create() {
        warmUp = warmUp(Duration.ofSeconds(30));
    }

    @AfterEach
    void close() {
        warmUp.close();
        loop.shutdownNow();
        pool.close();
    }

    private WarmUp warmUp(Duration connectionPatience) {
        return warmUp(connectionPatience, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    private WarmUp warmUp(Duration connectionPatience, Clock clock) {
        var alone = new SharedStart(Set.of("binance"), Duration.ofSeconds(30), () -> {
            target.calls.add("takeover");
            if (failingTakeovers.getAndDecrement() > 0) {
                throw new StoreException(new SQLException("made up by the test", "08006"));
            }
            return Resumed.NOTHING;
        });
        return new WarmUp("binance", store, target, alone, clock, new WarmUp.Timing(
                Duration.ofMillis(50), Duration.ofMillis(200), connectionPatience, Duration.ofMillis(10)));
    }

    @Test
    void asksForNoCandlesWithFullHistory() {
        // The hours are stored up to 9:00, and the last 90 minutes in blocks of 10 s. 60 are missing.
        for (long hour = FROM; hour < FROM + 23 * HOUR; hour += HOUR) {
            store.put(hour(hour, Set.of(BTC, ETH), hour == FROM + 5 * HOUR ? 60 : 0));
        }
        for (long minute = FROM + 23 * HOUR; minute < UNTIL; minute += MINUTE) {
            store.put(minute(minute, Set.of(BTC, ETH)));
        }
        start();
        deliver(0, BTC, ETH);

        awaitReady(BTC, ETH);
        assertEquals(Map.of(), exchange.requests);
        assertEquals(Map.of(BTC, OptionalLong.empty(), ETH, OptionalLong.empty()), target.ready);
        assertEquals(BAR, target.minute(BTC, FROM + 2 * HOUR));
        assertEquals(6, target.tens.get(UNTIL - MINUTE).size() * 6);
        assertEquals(List.of("takeover", "start"), target.calls);
        assertEquals(2, warmUp.ready());
    }

    @Test
    void fetchesADayInTwoRequestsAPair() {
        exchange.since(BTC, 0);
        exchange.since(ETH, 0);
        start();
        deliver(0, BTC, ETH);

        awaitReady(BTC, ETH);
        assertEquals(Map.of(BTC, 2, ETH, 2), exchange.requests);
        assertEquals(OptionalLong.empty(), target.ready.get(BTC));
        for (Instrument pair : List.of(BTC, ETH)) {
            assertEquals(BAR, target.minute(pair, FROM));
            assertEquals(BAR, target.minute(pair, UNTIL - MINUTE));
            assertNull(target.minute(pair, UNTIL), "it is not over");
        }
    }

    @Test
    void readsBackTheHoursItStored() {
        exchange.since(BTC, 0);
        start();
        deliver(0, BTC);
        awaitReady(BTC);
        warmUp.close();
        exchange.requests.clear();
        target.clear();

        List<BarChunk> stored = store.read("binance", 60, Instant.ofEpochMilli(FROM), Instant.ofEpochMilli(NOW));
        assertEquals(25, stored.size());
        warmUp = warmUp(Duration.ofSeconds(30));
        start();
        awaitReady(BTC);

        assertEquals(Map.of(), exchange.requests);
        assertEquals(BAR, target.minute(BTC, FROM + 7 * HOUR));
        assertEquals(BAR, target.minute(BTC, UNTIL - MINUTE));
    }

    @Test
    void aPairListedAnHourAgoIsNew() {
        long listed = UNTIL - HOUR;
        exchange.since(NEW, listed);
        start();
        deliver(0, NEW);

        awaitReady(NEW);
        assertEquals(OptionalLong.of(listed), target.ready.get(NEW));
        assertEquals(BAR, target.minute(NEW, listed));
        assertNull(target.minute(NEW, listed - MINUTE), "nobody could trade it");
    }

    @Test
    void aPairThatNeverTradedIsNew() {
        start();
        deliver(0, NEW);

        awaitReady(NEW);
        assertEquals(OptionalLong.of(UNTIL), target.ready.get(NEW));
    }

    @Test
    void aPairThatOnlyLacksHistoryIsNotNew() {
        exchange.since(BTC, UNTIL - HOUR);
        exchange.firstTraded.put(BTC, 0L);
        start();
        deliver(0, BTC);

        awaitReady(BTC);
        assertEquals(OptionalLong.empty(), target.ready.get(BTC));
        assertEquals(Bar.NONE, target.minute(BTC, UNTIL - 2 * HOUR), "it did not trade");
        assertEquals(BAR, target.minute(BTC, UNTIL - HOUR));
    }

    @Test
    void onePairThatAlwaysFailsHoldsUpNoOther(CapturedOutput output) {
        Instrument[] pairs = Stream.concat(Stream.of(BTC), Stream.of(pairs(9))).toArray(Instrument[]::new);
        exchange.failing.add(BTC);
        for (Instrument pair : pairs) {
            exchange.since(pair, 0);
        }
        start();
        deliver(0, pairs);

        awaitReady(pairs(9));
        assertFalse(target.ready.containsKey(BTC));
        assertTrue(exchange.requests.get(BTC) >= 3);

        exchange.failing.clear();
        awaitReady(BTC);
        assertEquals(List.of("takeover", "start", "ready"), target.calls);
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("BTCUSDT")).count(), output.getAll());
    }

    @Test
    void anOutageOfTheExchangeDelaysTheBeginning() throws InterruptedException {
        Instrument[] pairs = pairs(40);
        for (Instrument pair : pairs) {
            exchange.since(pair, 0);
            exchange.failing.add(pair);
        }
        start();
        deliver(0, pairs);
        FakeBinance.await("failures", () -> exchange.requests.size() == 40
                && exchange.requests.values().stream().allMatch(count -> count >= 5));
        for (int i = 0; i < 35; i++) {
            exchange.failing.remove(pairs[i]);
            Thread.sleep(20);
        }
        Thread.sleep(500);
        assertEquals(List.of(), target.calls, "35 of 40 are not 90%");
        assertEquals(0, warmUp.ready());

        exchange.failing.remove(pairs[35]);
        FakeBinance.await("the beginning", () -> warmUp.ready() == 36);
        assertEquals(List.of("takeover", "start"), target.calls);
        exchange.failing.clear();
        awaitReady(pairs);
        int stores = target.hours.get(FROM).size();
        assertTrue(stores <= 12, stores + " times"); // One for each 200 ms at most.
    }

    /** What the takeover returns is of no use to a detection without pairs. */
    @Test
    void doesNotBeginWithoutPairs() throws InterruptedException {
        start();
        deliver(0);
        Thread.sleep(300);
        assertEquals(List.of(), target.calls);
    }

    @Test
    void goesOnAfterAFailureWhileItReads(CapturedOutput output) {
        store.put(hour(FROM, Set.of(BTC), 0));
        AtomicInteger calls = new AtomicInteger();
        Clock clock = new Clock() {
            @Override
            public Instant instant() {
                if (calls.incrementAndGet() == 3) {
                    throw new IllegalStateException("made up by the test");
                }
                return Instant.ofEpochMilli(NOW);
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                throw new UnsupportedOperationException();
            }
        };
        warmUp = warmUp(Duration.ofSeconds(30), clock);
        exchange.since(BTC, 0);
        start();
        deliver(0, BTC);

        awaitReady(BTC);
        assertTrue(output.getAll().contains("made up by the test"));
        assertEquals(BAR, target.minute(BTC, FROM));
    }

    @Test
    void beginsWithThePairsOfTheMomentAfterAnOutage(CapturedOutput output) {
        exchange.since(BTC, 0);
        exchange.since(ETH, 0);
        exchange.failing.addAll(Set.of(BTC, ETH));
        start();
        deliver(0, BTC, ETH);
        FakeBinance.await("requests", () -> exchange.requests.size() == 2);
        TestDatabase.cutOff(url);
        exchange.failing.clear();
        FakeBinance.await("outage", () -> output.getAll().contains("Cannot store past candles"));
        deliver(0, BTC);
        TestDatabase.restore(url);

        awaitReady(BTC);
        assertEquals(Set.of(BTC), target.ready.keySet());
        assertEquals(1, warmUp.ready());
    }

    @Test
    void theFirstHeartbeatKnowsHowManyPairsThereAre() {
        exchange.since(BTC, 0);
        target.onStart = () -> target.countAtStart = warmUp.ready();
        start();
        deliver(0, BTC);

        awaitReady(BTC);
        assertEquals(1, target.countAtStart);
    }

    @Test
    void triesAgainIfTheDetectionCannotBegin() {
        exchange.since(BTC, 0);
        target.onStart = () -> {
            throw new IllegalStateException("made up by the test");
        };
        start();
        deliver(0, BTC);

        awaitReady(BTC);
        assertEquals(List.of("takeover", "start", "ready"), target.calls);
    }

    @Test
    void takesOverAgainAfterAFailure() {
        failingTakeovers.set(2);
        exchange.since(BTC, 0);
        start();
        deliver(0, BTC);

        awaitReady(BTC);
        assertEquals(List.of("takeover", "takeover", "takeover", "start"), target.calls);
    }

    @Test
    void closesAtOnceWhileItWaitsForAnotherExchange() throws InterruptedException {
        var both = new SharedStart(Set.of("binance", "bybit"), Duration.ofSeconds(60), () -> Resumed.NOTHING);
        warmUp = new WarmUp("binance", store, target, both, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC),
                new WarmUp.Timing(Duration.ofMillis(50), Duration.ofMillis(200), Duration.ofSeconds(30),
                        Duration.ofMillis(10)));
        exchange.since(BTC, 0);
        start();
        deliver(0, BTC);
        Thread.sleep(500);
        long startedAt = System.nanoTime();
        warmUp.close();

        assertTrue(System.nanoTime() - startedAt < 900_000_000L);
        assertEquals(List.of(), target.calls);
    }

    @Test
    void waitsForEveryConnection() throws InterruptedException {
        exchange.since(BTC, 0);
        exchange.since(ETH, 0);
        start();
        coverage.closed(second(1, ETH)); // Of a part of its pairs.
        coverage.connected(new ConnectionState("binance", 1, true));
        coverage.closed(second(1, ETH));
        Thread.sleep(300);
        assertEquals(Map.of(), target.ready, "connection 0 is missing");

        // It has not subscribed to all of its pairs before it is up.
        coverage.closed(second(0, BTC));
        Thread.sleep(300);
        assertEquals(Map.of(), target.ready);

        coverage.connected(new ConnectionState("binance", 0, true));
        coverage.closed(second(0, BTC, NEW));
        awaitReady(BTC, ETH, NEW);
        assertEquals(List.of("takeover", "start"), target.calls);
    }

    @Test
    void aMissingConnectionComesLater() {
        warmUp = warmUp(Duration.ofMillis(300));
        exchange.since(BTC, 0);
        exchange.since(ETH, 0);
        start();
        coverage.connected(new ConnectionState("binance", 1, false));
        deliver(0, BTC);
        awaitReady(BTC);

        deliver(1, ETH);
        awaitReady(ETH);
        assertEquals(List.of("takeover", "start", "ready"), target.calls);
    }

    @Test
    void aPairThatIsListedAgainIsPreparedAgain() {
        exchange.since(BTC, 0);
        exchange.since(ETH, 0);
        start();
        deliver(0, BTC, ETH);
        awaitReady(BTC, ETH);
        deliver(0, BTC);
        FakeBinance.await("one pair less", () -> warmUp.ready() == 1);
        target.ready.clear();

        deliver(0, BTC, ETH);
        awaitReady(ETH);
        assertEquals(Set.of(ETH), target.ready.keySet());
        assertEquals(2, warmUp.ready());
    }

    @Test
    void waitsForTheDatabase() throws InterruptedException {
        for (long hour = FROM; hour < UNTIL; hour += HOUR) {
            store.put(hour(hour, Set.of(BTC), 0));
        }
        TestDatabase.cutOff(url);
        start();
        deliver(0, BTC);
        Thread.sleep(500);
        assertEquals(List.of(), target.calls);

        TestDatabase.restore(url);
        awaitReady(BTC);
        assertEquals(Map.of(), exchange.requests);
    }

    @Test
    void closesAtOnceWhileItWaits() {
        exchange.holding = true;
        start();
        deliver(0, BTC);
        FakeBinance.await("request", () -> exchange.requests.containsKey(BTC));
        long startedAt = System.nanoTime();
        warmUp.close();

        assertTrue(System.nanoTime() - startedAt < 1_500_000_000L);
        assertEquals(List.of(), target.calls);
    }

    /** The adapter closes first, and then its calls end in one of two ways. */
    @Test
    void anAdapterThatClosedIsNoFailure(CapturedOutput output) {
        exchange.closed = true;
        start();
        deliver(0, BTC);
        FakeBinance.await("request", () -> exchange.requests.containsKey(BTC));
        warmUp.close();

        assertEquals(Map.of(BTC, 1), exchange.requests);
        assertFalse(output.getAll().contains("BTCUSDT"), output.getAll());
    }

    private void start() {
        warmUp.start(exchange, coverage, loop);
    }

    private void awaitReady(Instrument... pairs) {
        FakeBinance.await("ready pairs", () -> target.ready.keySet().containsAll(Set.of(pairs)));
        FakeBinance.await("count", () -> warmUp.ready() >= pairs.length);
    }

    /** A connection that is up delivers a second of these pairs. */
    private void deliver(int connection, Instrument... pairs) {
        coverage.connected(new ConnectionState("binance", connection, true));
        coverage.closed(second(connection, pairs));
    }

    private static ClosedSecond second(int connection, Instrument... pairs) {
        return new ClosedSecond("binance", connection, UNTIL, Set.of(pairs), Map.of(), Set.of());
    }

    private static Instrument pair(String base) {
        return new Instrument("binance", base + "USDT", base, "USDT");
    }

    private static Instrument[] pairs(int count) {
        return IntStream.range(0, count).mapToObj(i -> pair("P" + i)).toArray(Instrument[]::new);
    }

    /** With this many unknown minutes at its start. */
    private static BarChunk hour(long startMs, Set<Instrument> pairs, int unknown) {
        Map<Instrument, Bar[]> bars = new HashMap<>();
        for (Instrument pair : pairs) {
            Bar[] minutes = new Bar[60];
            for (int i = unknown; i < 60; i++) {
                minutes[i] = startMs + i * MINUTE < UNTIL ? BAR : null;
            }
            bars.put(pair, minutes);
        }
        return new BarChunk("binance", 60, startMs, bars);
    }

    private static BarChunk minute(long startMs, Set<Instrument> pairs) {
        Map<Instrument, Bar[]> bars = new HashMap<>();
        pairs.forEach(pair -> bars.put(pair, new Bar[] {BAR, BAR, BAR, BAR, BAR, BAR}));
        return new BarChunk("binance", 10, startMs, bars);
    }

    /** Pairs that traded in every minute since some time. */
    private static final class Exchange implements ExchangeAdapter {

        private final Map<Instrument, Long> since = new ConcurrentHashMap<>();
        final Map<Instrument, Long> firstTraded = new ConcurrentHashMap<>();
        final Map<Instrument, Integer> requests = new ConcurrentHashMap<>();
        final Set<Instrument> failing = ConcurrentHashMap.newKeySet();
        volatile boolean holding;
        volatile boolean closed;

        void since(Instrument pair, long fromMs) {
            since.put(pair, fromMs);
            firstTraded.put(pair, fromMs);
        }

        private void request(Instrument pair) throws IOException, InterruptedException {
            requests.merge(pair, 1, Integer::sum);
            if (closed) {
                throw new InterruptedException("closed");
            }
            if (holding) {
                new CountDownLatch(1).await();
            }
            if (failing.contains(pair)) {
                throw new IOException("made up by the test");
            }
        }

        @Override
        public Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException {
            request(pair);
            assertTrue(fromMs % MINUTE == 0 && toMs - fromMs <= 1_000 * MINUTE && toMs <= UNTIL);
            var minutes = new TreeMap<Long, Bar>();
            for (long at = Math.max(fromMs, since.getOrDefault(pair, Long.MAX_VALUE)); at < toMs; at += MINUTE) {
                minutes.put(at, BAR);
            }
            return new Candles(pair, minutes);
        }

        @Override
        public OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException {
            request(pair);
            Long first = firstTraded.get(pair);
            return first == null ? OptionalLong.empty() : OptionalLong.of(first);
        }

        @Override
        public String exchange() {
            return "binance";
        }

        @Override
        public void start(MarketListener listener) {
        }

        @Override
        public void close() {
        }
    }

    /** Remembers what a watch would be told. */
    private static final class Target implements WarmUp.Target {

        final Map<Instrument, OptionalLong> ready = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Map<Long, List<BarChunk>> hours = new ConcurrentHashMap<>();
        final Map<Long, List<BarChunk>> tens = new ConcurrentHashMap<>();
        volatile Runnable onStart = () -> { };
        volatile int countAtStart;

        @Override
        public void history(BarChunk chunk) {
            assertFalse(calls.contains("start") && ready.isEmpty());
            (chunk.barSeconds() == 60 ? hours : tens)
                    .computeIfAbsent(chunk.startMs(), start -> new CopyOnWriteArrayList<>()).add(chunk);
        }

        @Override
        public void start(String exchange, Resumed resumed, Map<Instrument, OptionalLong> pairs) {
            assertEquals("binance", exchange);
            assertNotNull(resumed);
            calls.add("start");
            onStart.run();
            ready.putAll(pairs);
        }

        @Override
        public void ready(Map<Instrument, OptionalLong> pairs) {
            calls.add("ready");
            ready.putAll(pairs);
        }

        void clear() {
            ready.clear();
            calls.clear();
            hours.clear();
            tens.clear();
        }

        Bar minute(Instrument pair, long ms) {
            Bar found = null;
            for (BarChunk hour : hours.getOrDefault(ms - ms % HOUR, List.of())) {
                Bar bar = hour.bar(pair, (int) (ms % HOUR / MINUTE));
                found = bar == null ? found : bar;
            }
            return found;
        }
    }
}

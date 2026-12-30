package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class HistoryWriterTest {

    private static final Instant START = Instant.parse("2026-12-25T10:00:00Z");
    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Duration RETRY_DELAY = Duration.ofMillis(50);

    private String url;
    private HikariDataSource pool;
    private BarStore store;
    private volatile boolean down;
    private final AtomicInteger refused = new AtomicInteger();

    @BeforeEach
    void openPool() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new BarStore(pool);
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    @Test
    void catchesUpAfterADatabaseOutage(CapturedOutput output) {
        try (var writer = new HistoryWriter(store, RETRY_DELAY)) {
            TestDatabase.cutOff(url);
            IntStream.range(0, 3).forEach(minute -> writer.add(block(minute)));
            FakeBinance.await("failure", () -> output.getAll().contains("Cannot store"));
            assertEquals(3, writer.waiting());
            TestDatabase.restore(url);

            FakeBinance.await("3 blocks", () -> stored().size() == 3);
            FakeBinance.await("empty writer", () -> writer.waiting() == 0);
            assertTrue(writer.takeBytes() > 0);
            assertEquals(0, writer.takeBytes());
        }
        assertEquals(List.of(0, 1, 2), stored());
        // Neither the address nor a stack trace that has it.
        assertFalse(output.getAll().contains("SQLException:"), output.getAll());
        assertFalse(output.getAll().lines().anyMatch(line -> line.contains("HistoryWriter")
                && line.contains("localhost")), output.getAll());
    }

    @Test
    void aLongOutageKeepsTheNewestHour(CapturedOutput output) {
        down = true;
        try (var writer = new HistoryWriter(new BarStore(switchable()), RETRY_DELAY)) {
            IntStream.range(0, 61).forEach(minute -> writer.add(block(minute)));
            assertEquals(60, writer.waiting());
            // An attempt with the oldest block may still be running. After two more there is none.
            int before = refused.get();
            FakeBinance.await("attempts", () -> refused.get() >= before + 2);
            down = false;

            FakeBinance.await("60 blocks", () -> writer.waiting() == 0);
        }
        assertEquals(IntStream.range(1, 61).boxed().toList(), stored());
        assertTrue(output.getAll().contains("Dropping " + block(0)), output.getAll());
    }

    /** A second exchange must not halve the outage that the first one gets over. */
    @Test
    void keepsAnHourOfEachExchange() {
        down = true;
        try (var writer = new HistoryWriter(new BarStore(switchable()), RETRY_DELAY)) {
            IntStream.range(0, 61).forEach(minute -> {
                writer.add(block(minute));
                writer.add(new BarChunk("bybit", 10, block(minute).startMs(), Map.of(
                        new Instrument("bybit", "BTCUSDT", "BTC", "USDT"),
                        new Bar[] {Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE})));
            });
            assertEquals(120, writer.waiting());
            down = false;
            FakeBinance.await("120 blocks", () -> writer.waiting() == 0);
        }
        assertEquals(60, stored().size());
        assertEquals(60, store.read("bybit", 10, START, START.plusSeconds(7_200)).size());
    }

    @Test
    void aDamagedBlockDoesNotHoldUpTheOthers(CapturedOutput output) throws SQLException {
        store.put(block(0));
        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute("update bar_chunk set body = '\\x0102'");
        }
        try (var writer = new HistoryWriter(store, RETRY_DELAY)) {
            writer.add(block(0));
            writer.add(block(1));
            FakeBinance.await("empty writer", () -> writer.waiting() == 0);
        }
        assertEquals(1, store.read("binance", 10, START.plusSeconds(60), START.plusSeconds(120)).size());
        assertTrue(output.getAll().contains("Dropping " + block(0)), output.getAll());
    }

    @Test
    void anErrorIsLoggedWithItsTrace(CapturedOutput output) {
        DataSource broken = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    throw new AssertionError("made up by the test");
                });
        try (var writer = new HistoryWriter(new BarStore(broken), RETRY_DELAY)) {
            writer.add(block(0));
            FakeBinance.await("failure", () -> output.getAll().contains("Cannot store"));
            FakeBinance.await("trace", () -> output.getAll().contains("at com.itwillf.store.BarStore.put("));
        }
    }

    @Test
    void closingWritesWhatIsLeft() {
        var writer = new HistoryWriter(store, RETRY_DELAY);
        IntStream.range(0, 20).forEach(minute -> writer.add(block(minute)));
        writer.close();

        assertEquals(20, stored().size());
    }

    @Test
    void closingDoesNotWaitLongForADatabaseThatIsDown() {
        down = true;
        var writer = new HistoryWriter(new BarStore(switchable()), RETRY_DELAY);
        writer.add(block(0));
        long startedAt = System.nanoTime();
        writer.close();

        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(tookMs >= 2_900 && tookMs < 4_000, tookMs + " ms");
    }

    private List<Integer> stored() {
        return store.read("binance", 10, START, START.plusSeconds(7_200)).stream()
                .map(chunk -> (int) (chunk.startMs() - START.toEpochMilli()) / 60_000)
                .toList();
    }

    private static BarChunk block(int minute) {
        Bar bar = new Bar(1, 1, 1, 1, 1, 0, 1);
        return new BarChunk("binance", 10, START.plusSeconds(minute * 60L).toEpochMilli(),
                Map.of(BTC, new Bar[] {bar, bar, bar, bar, bar, bar}));
    }

    /** The pool, refusing at once while {@link #down}. */
    private DataSource switchable() {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if (down) {
                        refused.incrementAndGet();
                        throw new SQLException("made up by the test");
                    }
                    try {
                        return method.invoke(pool, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}

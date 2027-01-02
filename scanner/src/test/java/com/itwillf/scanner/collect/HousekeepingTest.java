package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.store.BarStore;
import com.itwillf.store.Cleanup;
import com.itwillf.store.Database;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class HousekeepingTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:30:00Z");
    /** Due for deletion, but still within the hours that are rolled up. */
    private static final Instant OLD = NOW.minus(Duration.ofDays(3)).minus(Duration.ofMinutes(20));
    private static final Instant RECENT = NOW.minus(Duration.ofHours(1));

    private String url;
    private HikariDataSource pool;
    private BarStore store;
    private Housekeeping housekeeping;

    @BeforeEach
    void open() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new BarStore(pool);
        housekeeping = new Housekeeping(List.of("binance", "bybit"), store, new Cleanup(pool),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        housekeeping.close();
        pool.close();
    }

    @Test
    void rollsUpBeforeItDeletes() {
        put(OLD);

        housekeeping.run();

        assertEquals(0, count(10));
        assertEquals(1, count(60));
    }

    @Test
    void deletesEvenIfTheRollUpFails(CapturedOutput output) throws SQLException {
        put(OLD);
        put(RECENT);
        execute("update bar_chunk set body = '\\x0102'");

        housekeeping.run();

        assertEquals("[2026-12-25T09:30:00Z]", starts());
        assertTrue(output.getAll().contains("at com.itwillf.store.BarStore.rollUp("), output.getAll());
    }

    @Test
    void aFailureOnOneExchangeDoesNotStopTheNext() throws SQLException {
        put(OLD);
        execute("update bar_chunk set body = '\\x0102'");
        store.put(chunk("bybit", OLD));

        housekeeping.run();

        assertEquals(1, store.read("bybit", 60, Instant.EPOCH, NOW).size());
        assertEquals(0, store.read("bybit", 10, Instant.EPOCH, NOW).size());
    }

    @Test
    void everyRoundRollsUpAndDeletes() {
        housekeeping.run();
        put(OLD);

        housekeeping.run();

        assertEquals(0, count(10));
        assertEquals(1, count(60));
    }

    @Test
    void doesNotLogWhereTheDatabaseIs(CapturedOutput output) {
        pool.close();
        // Nobody listens on port 1.
        pool = Database.open("postgresql://u:p@localhost:1/db", 1);
        try (var unreachable = new Housekeeping(List.of("binance", "bybit"), new BarStore(pool), new Cleanup(pool),
                Clock.fixed(NOW, ZoneOffset.UTC))) {
            unreachable.run();
        }

        assertTrue(output.getAll().contains("Could not delete old price history"), output.getAll());
        assertFalse(output.getAll().contains("localhost:1 "), output.getAll());
    }

    private void put(Instant start) {
        store.put(chunk("binance", start));
    }

    private static BarChunk chunk(String exchange, Instant start) {
        return new BarChunk(exchange, 10, start.toEpochMilli(),
                Map.of(new Instrument(exchange, "BTCUSDT", "BTC", "USDT"),
                        new Bar[] {Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE}));
    }

    private int count(int barSeconds) {
        return store.read("binance", barSeconds, Instant.EPOCH, NOW).size();
    }

    private String starts() throws SQLException {
        try (var connection = Database.connect(url); var statement = connection.createStatement();
             var rows = statement.executeQuery("select start_at from bar_chunk order by start_at")) {
            var starts = new ArrayList<Instant>();
            while (rows.next()) {
                starts.add(rows.getObject(1, OffsetDateTime.class).toInstant());
            }
            return starts.toString();
        }
    }

    private void execute(String sql) throws SQLException {
        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}

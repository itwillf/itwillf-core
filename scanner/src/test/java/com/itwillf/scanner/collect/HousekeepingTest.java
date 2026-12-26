package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HousekeepingTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:30:00Z");
    /** Due for deletion, but still within the hours that are rolled up. */
    private static final Instant OLD = NOW.minus(Duration.ofDays(3)).minus(Duration.ofMinutes(20));
    private static final Instant RECENT = NOW.minus(Duration.ofHours(1));
    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");

    private String url;
    private HikariDataSource pool;
    private BarStore store;
    private Housekeeping housekeeping;

    @BeforeEach
    void open() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new BarStore(pool);
        housekeeping = new Housekeeping("binance", store, new Cleanup(pool), Clock.fixed(NOW, ZoneOffset.UTC));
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
    void deletesEvenIfTheRollUpFails() throws SQLException {
        put(OLD);
        put(RECENT);
        execute("update bar_chunk set body = '\\x0102'");

        housekeeping.run();

        assertEquals("[2026-12-25T09:30:00Z]", starts());
    }

    @Test
    void deletesOnlyOnceAnHour() {
        housekeeping.run();
        put(OLD);
        for (int i = 0; i < 5; i++) {
            housekeeping.run();
        }
        assertEquals(1, count(10));

        housekeeping.run();
        assertEquals(0, count(10));
    }

    private void put(Instant start) {
        store.put(new BarChunk("binance", 10, start.toEpochMilli(), Map.of(BTC,
                new Bar[] {Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE, Bar.NONE})));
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

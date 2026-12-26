package com.itwillf.store;

import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CleanupTest {

    private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
    private static final int MEGABYTE = 1 << 20;

    private final Random random = new Random(1);
    private String url;
    private HikariDataSource pool;

    @BeforeEach
    void openPool() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    @Test
    void keepsWhatIsWithinItsTime() throws SQLException {
        publish(1, 366);
        publish(2, 364);
        publish(3, 31);
        publish(4, 29);
        addBars(10, Duration.ofHours(73), 10);
        addBars(10, Duration.ofHours(71), 10);
        addBars(60, Duration.ofDays(31), 10);
        addBars(60, Duration.ofDays(29), 10);

        var result = new Cleanup(pool).run(NOW);

        assertEquals(new Cleanup.Result(1, 3, 2), result);
        assertEquals("2 3 4", query("select string_agg(coin, ' ' order by coin) from event"));
        assertEquals("4", query("select string_agg(coin, ' ')"
                + " from event_revision r join event e on e.id = r.event_id"));
        assertEquals("10:71 60:696", query("select string_agg(bar_seconds || ':'"
                + " || extract(epoch from timestamptz '" + NOW + "' - start_at)::int / 3600, ' '"
                + " order by bar_seconds) from bar_chunk"));
    }

    @Test
    void deletesOnlyEnoughBarsWhenTooLarge() throws SQLException {
        // Both kinds of bars, 30 blocks of 100 kB, the oldest first.
        for (int i = 30; i > 0; i--) {
            addBars(i % 2 == 0 ? 10 : 60, Duration.ofHours(i), 100_000);
        }
        var cleanup = new Cleanup(pool, MEGABYTE);

        int deleted = cleanup.run(NOW).bars();

        int left = Integer.parseInt(query("select count(*) from bar_chunk"));
        assertEquals(30 - deleted, left);
        // The small tables count too.
        assertTrue(left >= 7 && left <= 10, left + " blocks left");
        assertEquals(String.valueOf(left), query("select extract(epoch from timestamptz '" + NOW
                + "' - min(start_at))::int / 3600 from bar_chunk"));
        assertEquals(0, cleanup.run(NOW).bars());
    }

    @Test
    void neverDeletesEventsForSpace() throws SQLException {
        publish(1, 29);
        addBars(10, Duration.ofHours(1), 10);

        assertEquals(new Cleanup.Result(0, 0, 1), new Cleanup(pool, 1).run(NOW));

        assertEquals("1", query("select count(*) from event"));
        assertEquals("1", query("select count(*) from event_revision"));
    }

    /** An event, and its first revision, last updated this many days ago. */
    private void publish(int number, int daysAgo) {
        Instant at = NOW.minus(Duration.ofDays(daysAgo));
        new EventStore(pool).claim().publish(List.of(EventSamples.pump(new UUID(0, number),
                String.valueOf(number), Level.MOVE, Phase.BUILDING, at, at)));
    }

    private void addBars(int barSeconds, Duration ago, int bytes) throws SQLException {
        byte[] body = new byte[bytes];
        random.nextBytes(body);
        try (Connection connection = pool.getConnection();
             var statement = connection.prepareStatement("insert into bar_chunk values ('binance', ?, ?, ?)")) {
            statement.setInt(1, barSeconds);
            statement.setObject(2, NOW.minus(ago).atOffset(ZoneOffset.UTC));
            statement.setBytes(3, body);
            statement.executeUpdate();
        }
    }

    private String query(String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}

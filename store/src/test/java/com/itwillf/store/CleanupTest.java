package com.itwillf.store;

import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void forgetsOldMemory() throws SQLException {
        var publisher = new EventStore(pool).claim();
        publisher.publishTracked(List.of(
                tracked(1, Phase.OVER, Duration.ofMinutes(61)),
                tracked(2, Phase.OVER, Duration.ofMinutes(59)),
                tracked(3, Phase.BUILDING, Duration.ofMinutes(61))));
        String revisions = "select string_agg(coin || ':' || revision, ' ' order by coin) from event";

        var result = new Cleanup(pool).run(NOW);

        assertEquals(new Cleanup.Result(0, 0, 0), result);
        assertEquals("2 3", query("select string_agg(coin, ' ' order by coin) from event where memory is not null"));
        assertEquals("1:1 2:2 3:3", query(revisions));
    }

    /** It is the least important, and the space may be running out. */
    @Test
    void deletesEverythingEvenIfTheMemoryCannotBeForgotten() throws SQLException {
        new EventStore(pool).claim().publishTracked(List.of(tracked(1, Phase.OVER, Duration.ofDays(31))));
        addBars(10, Duration.ofHours(73), 10);
        addBars(10, Duration.ofHours(1), 10);
        execute("create function refuse() returns trigger language plpgsql as"
                + " $$ begin raise exception 'made up'; end $$");
        execute("create trigger refuse before update on event execute function refuse()");

        assertThrows(StoreException.class, () -> new Cleanup(pool, 1).run(NOW));

        assertEquals("0", query("select count(*) from event_revision"));
        assertEquals("0", query("select count(*) from bar_chunk"));
    }

    @Test
    void forgetsMemoryInBatchesThatEachCommit() throws SQLException {
        logBatches("update", "event");
        execute("insert into event (id, revision, coin, level, phase, started_at, updated_at, on_page, body, memory)"
                + " select gen_random_uuid(), n, 'X', 'move', 'over', at, at, true,"
                + " jsonb_build_object('endedAt', at), '{}'"
                + " from generate_series(1, 2100) n, (select timestamptz '" + NOW + "' - interval '2 hours' as at) t");

        new Cleanup(pool).run(NOW);

        assertEquals("1000 1000 100", batches("event"));
        assertEquals("0", query("select count(*) from event where memory is not null"));
    }

    private static TrackedEvent tracked(int number, Phase phase, Duration ago) {
        Instant at = NOW.minus(ago);
        return new TrackedEvent(
                EventSamples.pump(new UUID(0, number), String.valueOf(number), Level.MOVE, phase, at, at),
                new EventMemory("ABCUSDT", Map.of("ABCUSDT", 1.0), 1.2, 0, 1_000, 2_000,
                        EventMemory.NOT_INTERRUPTED, Map.of(), 1, 2, EventMemory.NOT_PAST_START, null, null, false));
    }

    @Test
    void deletesInBatchesThatEachCommit() throws SQLException {
        logBatches("delete", "bar_chunk", "event_revision", "event");
        publish(1, 1);
        String event = query("select id from event");
        execute("insert into event_revision select '" + event + "', n + 1000, timestamptz '" + NOW
                + "' - interval '31 days', '{}' from generate_series(1, 1100) n");
        execute("insert into event select gen_random_uuid(), n + 1000, 'X', 'move', 'ended', at, at, true, '{}'"
                + " from generate_series(1, 1100) n, (select timestamptz '" + NOW + "' - interval '366 days' as at) t");
        execute("insert into bar_chunk select 'binance', 10, timestamptz '" + NOW
                + "' - interval '4 days' - n * interval '1 minute', '\\x01' from generate_series(1, 450) n");

        assertEquals(new Cleanup.Result(1_100, 1_100, 450), new Cleanup(pool).run(NOW));
        assertEquals("1000 100", batches("event"));
        assertEquals("1000 100", batches("event_revision"));
        assertEquals("200 200 50", batches("bar_chunk"));

        execute("truncate batch");
        execute("insert into bar_chunk select 'binance', 10, timestamptz '" + NOW
                + "' - n * interval '1 minute', '\\x01' from generate_series(1, 450) n");

        assertEquals(new Cleanup.Result(0, 0, 450), new Cleanup(pool, 1).run(NOW));
        assertEquals("200 200 50", batches("bar_chunk"));
    }

    /** From now on, for {@link #batches}. */
    private void logBatches(String operation, String... tables) throws SQLException {
        execute("create table batch (tx xid8 default pg_current_xact_id(), source text, changed int)");
        execute("""
                create function log_batch() returns trigger language plpgsql as $$ begin
                  insert into batch (source, changed) select tg_table_name, count(*) from before;
                  return null;
                end $$""");
        for (String table : tables) {
            execute("create trigger log_batch after " + operation + " on " + table
                    + " referencing old table as before for each statement execute function log_batch()");
        }
    }

    /** How many rows each transaction changed. Those that changed none are left out. */
    private String batches(String table) throws SQLException {
        return query("select string_agg(changed::text, ' ' order by tx) from (select tx, sum(changed) as changed"
                + " from batch where source = '" + table + "' and changed > 0 group by tx) b");
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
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

package com.itwillf.store;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import javax.sql.DataSource;

/**
 * Deletes bars that are older than their time, and the oldest ones if the database is too large.
 * Events and their history are kept forever, to design trading strategies with. Events only lose
 * their memory soon after they end. Database failures are {@link StoreException}s.
 */
public final class Cleanup {

    static final Duration TEN_SECOND_BARS_KEPT = Duration.ofDays(3);
    private static final Duration MINUTE_BARS_KEPT = Duration.ofDays(30);
    /** After its end. The scanner goes on with an event only within this time. */
    private static final Duration MEMORY_KEPT = Duration.ofHours(1);

    /** 3.5 GB of the 5 GB that the database may hold. */
    private static final long MAX_BYTES = 3_500_000_000L;

    /**
     * How many rows one statement deletes or changes. Each must end well within the 10 s that a
     * connection waits for an answer, also after a long stop, or the same statement would fail again
     * and again.
     */
    private static final int BLOCKS_PER_BATCH = 200;
    private static final int ROWS_PER_BATCH = 1_000;

    private final DataSource dataSource;
    private final long maxBytes;

    public Cleanup(DataSource dataSource) {
        this(dataSource, MAX_BYTES);
    }

    Cleanup(DataSource dataSource, long maxBytes) {
        this.dataSource = dataSource;
        this.maxBytes = maxBytes;
    }

    /**
     * Returns how many blocks of bars were deleted. Each batch is a transaction of its own, so a
     * failure keeps what was done before it.
     */
    public int run(Instant now) {
        int deleted = deleteBars(10, now.minus(TEN_SECOND_BARS_KEPT))
                + deleteBars(60, now.minus(MINUTE_BARS_KEPT))
                + deleteBarsForSpace();
        // Last, so that its failure stops no delete: that would let the database grow.
        forgetMemory(now.minus(MEMORY_KEPT));
        return deleted;
    }

    /** It can be 10 kB an event. No reader sees it, so the revision stays. */
    private void forgetMemory(Instant endedBefore) {
        inBatches("update event set memory = null where ctid = any(array(select ctid from event"
                + " where memory is not null and phase = 'over' and (body ->> 'endedAt')::timestamptz < ?"
                + " limit " + ROWS_PER_BATCH + "))", ROWS_PER_BATCH,
                statement -> Publisher.setInstant(statement, 1, endedBefore));
    }

    private int deleteBars(int barSeconds, Instant before) {
        return inBatches("delete from bar_chunk where ctid = any(array(select ctid from bar_chunk"
                + " where bar_seconds = " + barSeconds + " and start_at < ? limit " + BLOCKS_PER_BATCH + "))",
                BLOCKS_PER_BATCH, statement -> Publisher.setInstant(statement, 1, before));
    }

    /**
     * Keeps the newest bars that fit, and deletes the oldest first. Counts the blocks themselves,
     * because the files of a table, and so {@code pg_database_size}, do not shrink after a delete:
     * PostgreSQL only uses the space again. Going by the files would delete all history.
     */
    private int deleteBarsForSpace() {
        return inBatches("""
                delete from bar_chunk where ctid = any(array(
                  select row_id from (
                    select ctid as row_id, sum(pg_column_size(body))
                      over (order by start_at desc, bar_seconds, exchange) as bytes_from_here_on
                    from bar_chunk) sized
                  where bytes_from_here_on > ? - (
                    select sum(pg_total_relation_size(oid)) from pg_class
                    where relkind = 'r' and relnamespace = current_schema()::regnamespace
                      and relname <> 'bar_chunk')
                  order by bytes_from_here_on desc
                  limit %d))
                """.formatted(BLOCKS_PER_BATCH), BLOCKS_PER_BATCH, statement -> statement.setLong(1, maxBytes));
    }

    private interface Parameters {
        void set(PreparedStatement statement) throws SQLException;
    }

    /** Repeats a statement that deletes or changes at most {@code batch} rows until it finds fewer. */
    private int inBatches(String sql, int batch, Parameters parameters) {
        int total = 0;
        int changed;
        do {
            changed = EventStore.inTransaction(dataSource, connection -> {
                try (var statement = connection.prepareStatement(sql)) {
                    parameters.set(statement);
                    return statement.executeUpdate();
                }
            });
            total += changed;
        } while (changed == batch);
        return total;
    }
}

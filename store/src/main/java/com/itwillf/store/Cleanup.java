package com.itwillf.store;

import java.time.Duration;
import java.time.Instant;
import javax.sql.DataSource;

/**
 * Deletes what is older than its time, and the oldest bars if the database is too large. Events are
 * never deleted for space. Database failures are {@link StoreException}s.
 */
public final class Cleanup {

    static final Duration TEN_SECOND_BARS_KEPT = Duration.ofDays(3);
    private static final Duration MINUTE_BARS_KEPT = Duration.ofDays(30);
    private static final Duration REVISIONS_KEPT = Duration.ofDays(30);
    private static final Duration EVENTS_KEPT = Duration.ofDays(365);

    /** 3.5 GB of the 5 GB that the database may hold. */
    private static final long MAX_BYTES = 3_500_000_000L;

    private final DataSource dataSource;
    private final long maxBytes;

    /** How many rows were deleted. */
    public record Result(int events, int revisions, int bars) {
    }

    public Cleanup(DataSource dataSource) {
        this(dataSource, MAX_BYTES);
    }

    Cleanup(DataSource dataSource, long maxBytes) {
        this.dataSource = dataSource;
        this.maxBytes = maxBytes;
    }

    /** Each table is a transaction of its own, so a failure keeps what was done before it. */
    public Result run(Instant now) {
        // Before the events, which would take their revisions with them uncounted.
        int revisions = deleteBefore("delete from event_revision where at < ?", now.minus(REVISIONS_KEPT));
        int events = deleteBefore("delete from event where updated_at < ?", now.minus(EVENTS_KEPT));
        int bars = deleteBefore("delete from bar_chunk where bar_seconds = 10 and start_at < ?",
                now.minus(TEN_SECOND_BARS_KEPT))
                + deleteBefore("delete from bar_chunk where bar_seconds = 60 and start_at < ?",
                now.minus(MINUTE_BARS_KEPT))
                + deleteBarsForSpace();
        return new Result(events, revisions, bars);
    }

    private int deleteBefore(String sql, Instant before) {
        return EventStore.inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(sql)) {
                Publisher.setInstant(statement, 1, before);
                return statement.executeUpdate();
            }
        });
    }

    /**
     * Keeps the newest bars that fit. Counts the blocks themselves, because the files of a table,
     * and so {@code pg_database_size}, do not shrink after a delete: PostgreSQL only uses the space
     * again. Going by the files would delete all history.
     */
    private int deleteBarsForSpace() {
        return EventStore.inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement("""
                    delete from bar_chunk using (
                      select exchange, bar_seconds, start_at, sum(pg_column_size(body))
                        over (order by start_at desc, bar_seconds, exchange) as bytes_from_here_on
                      from bar_chunk) sized
                    where bar_chunk.exchange = sized.exchange
                      and bar_chunk.bar_seconds = sized.bar_seconds
                      and bar_chunk.start_at = sized.start_at
                      and bytes_from_here_on > ? - (
                        select sum(pg_total_relation_size(oid)) from pg_class
                        where relkind = 'r' and relnamespace = current_schema()::regnamespace
                          and relname <> 'bar_chunk')
                    """)) {
                statement.setLong(1, maxBytes);
                return statement.executeUpdate();
            }
        });
    }
}

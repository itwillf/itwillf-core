package com.itwillf.store;

import com.itwillf.core.market.BarChunk;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.sql.DataSource;

/**
 * Price history in PostgreSQL, a compressed block for each period of an exchange. Several scanners
 * may write the same block. Database failures are {@link StoreException}s; a stored block that
 * cannot be read is an {@link IllegalArgumentException}.
 */
public final class BarStore {

    /** How long after its end an hour is rolled up, so that its last minutes have been written. */
    private static final Duration ROLL_UP_DELAY = Duration.ofMinutes(5);
    /** Hours rolled up again each time, to take in minutes that arrived late. */
    private static final Duration ROLL_UP_AGAIN = Duration.ofHours(2);
    private static final Duration HOUR = Duration.ofHours(1);
    /** Keeps the driver from holding every compressed block of a long period at once. */
    private static final int FETCH_SIZE = 50;

    private final DataSource dataSource;

    public BarStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * Stores the block, merged with what is already stored for its period. Returns the compressed
     * size of the given block in bytes.
     */
    public int put(BarChunk chunk) {
        byte[] body = BarChunkCodec.encode(chunk);
        return EventStore.inTransaction(dataSource, connection -> {
            // Again only if a cleanup deleted the row between the two statements.
            while (!insert(connection, chunk, body) && !mergeIntoStored(connection, chunk)) {
            }
            return body.length;
        });
    }

    /** The blocks that start in this period, oldest first. {@code to} is excluded. */
    public List<BarChunk> read(String exchange, int barSeconds, Instant from, Instant to) {
        return EventStore.inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "select start_at, body from bar_chunk where exchange = ? and bar_seconds = ?"
                            + " and start_at >= ? and start_at < ? order by start_at")) {
                statement.setFetchSize(FETCH_SIZE);
                statement.setString(1, exchange);
                statement.setInt(2, barSeconds);
                Publisher.setInstant(statement, 3, from);
                Publisher.setInstant(statement, 4, to);
                try (var rows = statement.executeQuery()) {
                    var chunks = new ArrayList<BarChunk>();
                    while (rows.next()) {
                        long startMs = rows.getObject(1, OffsetDateTime.class).toInstant().toEpochMilli();
                        chunks.add(BarChunkCodec.decode(exchange, barSeconds, startMs, rows.getBytes(2)));
                    }
                    return chunks;
                }
            }
        });
    }

    /**
     * Builds hour blocks from the 10 s blocks: the last 2 finished hours, and every hour of the past
     * 3 days that has none yet. An hour with a block that cannot be read does not hold up the
     * others; the failure is thrown at the end.
     */
    public void rollUp(String exchange, Instant now) {
        IllegalArgumentException unreadable = null;
        for (Instant hour : hoursToRollUp(exchange, now)) {
            try {
                List<BarChunk> minutes = read(exchange, 10, hour, hour.plus(HOUR));
                if (!minutes.isEmpty()) { // a cleanup may have been faster
                    put(BarChunk.hour(hour.toEpochMilli(), minutes));
                }
            } catch (IllegalArgumentException e) {
                if (unreadable == null) {
                    unreadable = e;
                } else {
                    unreadable.addSuppressed(e);
                }
            }
        }
        if (unreadable != null) {
            throw unreadable;
        }
    }

    private List<Instant> hoursToRollUp(String exchange, Instant now) {
        Instant finishedUntil = now.minus(ROLL_UP_DELAY).truncatedTo(ChronoUnit.HOURS);
        return EventStore.inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement("""
                    select hour from (
                      select distinct date_trunc('hour', start_at, 'UTC') as hour from bar_chunk
                      where exchange = ? and bar_seconds = 10 and start_at >= ? and start_at < ?) hours
                    where hour >= ? or not exists (
                      select 1 from bar_chunk where exchange = ? and bar_seconds = 60 and start_at = hour)
                    order by hour
                    """)) {
                statement.setString(1, exchange);
                Publisher.setInstant(statement, 2, finishedUntil.minus(Cleanup.TEN_SECOND_BARS_KEPT));
                Publisher.setInstant(statement, 3, finishedUntil);
                Publisher.setInstant(statement, 4, finishedUntil.minus(ROLL_UP_AGAIN));
                statement.setString(5, exchange);
                try (var rows = statement.executeQuery()) {
                    var hours = new ArrayList<Instant>();
                    while (rows.next()) {
                        hours.add(rows.getObject(1, OffsetDateTime.class).toInstant());
                    }
                    return hours;
                }
            }
        });
    }

    /** False if the block exists. Waits for another writer that is just inserting it. */
    private static boolean insert(Connection connection, BarChunk chunk, byte[] body) throws SQLException {
        try (var statement = connection.prepareStatement(
                "insert into bar_chunk (exchange, bar_seconds, start_at, body) values (?, ?, ?, ?)"
                        + " on conflict do nothing")) {
            setKey(statement, 1, chunk);
            statement.setBytes(4, body);
            return statement.executeUpdate() == 1;
        }
    }

    /** False if there is no such block. The row stays locked until the commit. */
    private static boolean mergeIntoStored(Connection connection, BarChunk chunk) throws SQLException {
        byte[] stored;
        try (var statement = connection.prepareStatement("select body from bar_chunk"
                + " where exchange = ? and bar_seconds = ? and start_at = ? for update")) {
            setKey(statement, 1, chunk);
            try (var row = statement.executeQuery()) {
                if (!row.next()) {
                    return false;
                }
                stored = row.getBytes(1);
            }
        }
        byte[] merged = BarChunkCodec.encode(chunk.merge(BarChunkCodec.decode(
                chunk.exchange(), chunk.barSeconds(), chunk.startMs(), stored)));
        // Most roll-ups change nothing, and every update leaves a dead copy of the block behind.
        if (!Arrays.equals(merged, stored)) {
            try (var statement = connection.prepareStatement("update bar_chunk set body = ?"
                    + " where exchange = ? and bar_seconds = ? and start_at = ?")) {
                statement.setBytes(1, merged);
                setKey(statement, 2, chunk);
                statement.executeUpdate();
            }
        }
        return true;
    }

    private static void setKey(PreparedStatement statement, int index, BarChunk chunk) throws SQLException {
        statement.setString(index, chunk.exchange());
        statement.setInt(index + 1, chunk.barSeconds());
        Publisher.setInstant(statement, index + 2, Instant.ofEpochMilli(chunk.startMs()));
    }
}

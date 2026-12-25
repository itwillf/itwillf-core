package com.itwillf.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Events and scanner status in PostgreSQL. Database failures are {@link StoreException}s. */
public final class EventStore {

    private final DataSource dataSource;

    public EventStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Takes over publishing: every earlier {@link Publisher} can no longer write. */
    public Publisher claim() {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "update publisher set number = number + 1 where id = 1 returning number");
                 var row = statement.executeQuery()) {
                row.next();
                return new Publisher(dataSource, row.getLong(1));
            }
        });
    }

    /** The revision of the last published change, 0 before the first. */
    public long currentRevision() {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement("select revision from publisher where id = 1");
                 var row = statement.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        });
    }

    /** The events shown on the page, newest start first. */
    public List<StoredEvent> latest(int limit) {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "select id, revision, body::text from event where on_page"
                            + " order by started_at desc, id limit ?")) {
                statement.setInt(1, limit);
                return events(statement);
            }
        });
    }

    /**
     * The events changed after {@code revision}, in their latest state, lowest revision first.
     * Includes events merged away, so that a reader can remove them.
     */
    public List<StoredEvent> changedAfter(long revision, int limit) {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "select id, revision, body::text from event where revision > ?"
                            + " order by revision limit ?")) {
                statement.setLong(1, revision);
                statement.setInt(2, limit);
                return events(statement);
            }
        });
    }

    /** The last heartbeat's status as JSON. */
    public Optional<String> statusJson() {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement("select body::text from scanner_status where id = 1");
                 var row = statement.executeQuery()) {
                return row.next() ? Optional.of(row.getString(1)) : Optional.empty();
            }
        });
    }

    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Runs the work on one connection, committing all of it or none. */
    static <T> T inTransaction(DataSource dataSource, Work<T> work) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (Throwable failure) {
                // On a broken connection the rollback fails too, and must not replace the cause.
                try {
                    connection.rollback();
                } catch (SQLException | RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException e) {
            throw new StoreException(e);
        }
    }

    private static List<StoredEvent> events(PreparedStatement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            var events = new ArrayList<StoredEvent>();
            while (rows.next()) {
                events.add(new StoredEvent(
                        rows.getObject(1, UUID.class), rows.getLong(2), rows.getString(3)));
            }
            return events;
        }
    }
}

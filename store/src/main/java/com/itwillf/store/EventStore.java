package com.itwillf.store;

import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.feed.PageEvent;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Events and scanner status in PostgreSQL. Database failures are {@link StoreException}s. */
public final class EventStore {

    private static final System.Logger LOG = System.getLogger(EventStore.class.getName());

    /** A condition on {@code event}. An event's exchange, the parameter, is that of its venues. */
    static final String OF_EXCHANGE =
            "body -> 'venues' @> jsonb_build_array(jsonb_build_object('exchange', ?::text))";

    private static final String PAGE_COLUMNS = "id, revision, started_at, on_page, body::text";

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
    public List<PageEvent> latest(int limit) {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "select " + PAGE_COLUMNS + " from event where on_page"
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
    public List<PageEvent> changedAfter(long revision, int limit) {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement(
                    "select " + PAGE_COLUMNS + " from event where revision > ?"
                            + " order by revision limit ?")) {
                statement.setLong(1, revision);
                statement.setInt(2, limit);
                return events(statement);
            }
        });
    }

    /**
     * Events of this exchange that are not over, or ended after {@code endedAfter}, with their
     * memory, oldest start first. One that cannot be read is left out.
     */
    public List<TrackedEvent> resumable(String exchange, Instant endedAfter) {
        return inTransaction(dataSource, connection -> {
            try (var statement = connection.prepareStatement("""
                    select id, body::text, memory::text from event
                    where memory is not null and %s
                      and (phase <> 'over' or (body ->> 'endedAt')::timestamptz > ?)
                    order by started_at, id
                    """.formatted(OF_EXCHANGE))) {
                statement.setString(1, exchange);
                Publisher.setInstant(statement, 2, endedAfter);
                try (ResultSet rows = statement.executeQuery()) {
                    var events = new ArrayList<TrackedEvent>();
                    while (rows.next()) {
                        try {
                            events.add(new TrackedEvent(EventJson.readEvent(rows.getString(2)),
                                    EventJson.readMemory(rows.getString(3))));
                        } catch (RuntimeException e) {
                            // Only the kind of failure: its message can quote what was stored.
                            LOG.log(System.Logger.Level.WARNING, "Cannot go on with event {0}: {1}",
                                    rows.getObject(1, UUID.class), e.getClass().getSimpleName());
                        }
                    }
                    return events;
                }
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

    private static List<PageEvent> events(PreparedStatement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            var events = new ArrayList<PageEvent>();
            while (rows.next()) {
                events.add(new PageEvent(
                        rows.getObject(1, UUID.class), rows.getLong(2),
                        rows.getObject(3, OffsetDateTime.class).toInstant(), rows.getBoolean(4), rows.getString(5)));
            }
            return events;
        }
    }
}

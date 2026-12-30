package com.itwillf.store;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.status.ScannerStatus;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import tools.jackson.databind.node.ObjectNode;

/**
 * Every write of events, of coin links and of the scanner status. Each one is a single transaction that fails with
 * {@link StalePublisherException} once a newer publisher has claimed the store.
 */
public final class Publisher {

    /** How often an event's history is kept while its phase and level stay the same. */
    private static final Duration HISTORY_INTERVAL = Duration.ofSeconds(60);

    private final DataSource dataSource;
    private final long number;

    Publisher(DataSource dataSource, long number) {
        this.dataSource = dataSource;
        this.number = number;
    }

    public long number() {
        return number;
    }

    /** An event to store, with its memory as JSON, or null. */
    private record Change(Event event, String memory) {
    }

    /** Stores the events, giving each the next revision, and returns them with those revisions. */
    public List<Event> publish(List<Event> events) {
        return store(events.stream().map(event -> new Change(event, null)).toList());
    }

    /** Like {@link #publish}, and keeps what {@link EventStore#resumable} needs to go on. */
    public List<Event> publishTracked(List<TrackedEvent> events) {
        return store(events.stream()
                .map(tracked -> new Change(tracked.event(), EventJson.write(tracked.memory())))
                .toList());
    }

    private List<Event> store(List<Change> changes) {
        if (changes.isEmpty()) {
            return List.of();
        }
        return EventStore.inTransaction(dataSource, connection -> {
            long revision = reserveRevisions(connection, changes.size());
            var published = new ArrayList<Event>(changes.size());
            for (Change change : changes) {
                Event numbered = change.event().withRevision(revision++);
                String body = EventJson.write(numbered);
                // Decided before the upsert, which overwrites the phase and level compared against.
                boolean keep = needsHistory(connection, numbered);
                upsert(connection, numbered, body, change.memory());
                if (keep) {
                    addHistory(connection, numbered.id(), numbered.revision(), numbered.updatedAt(), body);
                }
                published.add(numbered);
            }
            return List.copyOf(published);
        });
    }

    /**
     * Ends the events that are open but not among {@code kept}, because nobody goes on with them,
     * and forgets their memory. Returns how many. Works on the stored JSON, so that an event this
     * version cannot read ends too and keeps every other field.
     */
    public int endLost(Set<UUID> kept, Instant now) {
        return EventStore.inTransaction(dataSource, connection -> {
            // First, so that no newer publisher changes them meanwhile.
            checkCurrent(connection);
            Map<UUID, ObjectNode> lost = openEvents(connection);
            lost.keySet().removeAll(kept);
            if (lost.isEmpty()) {
                return 0;
            }
            long revision = reserveRevisions(connection, lost.size());
            for (Map.Entry<UUID, ObjectNode> event : lost.entrySet()) {
                String body = EventJson.write(event.getValue()
                        .put("revision", revision)
                        .put("phase", text(Phase.OVER))
                        .put("endReason", text(EndReason.DATA_LOST))
                        .put("endedAt", now.toString())
                        .put("updatedAt", now.toString())
                        .put("dataInterrupted", false));
                end(connection, event.getKey(), revision, now, body);
                addHistory(connection, event.getKey(), revision, now, body);
                revision++;
            }
            return lost.size();
        });
    }

    private static Map<UUID, ObjectNode> openEvents(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(
                "select id, body::text from event where phase <> 'over' order by started_at, id");
             var rows = statement.executeQuery()) {
            var events = new LinkedHashMap<UUID, ObjectNode>();
            while (rows.next()) {
                events.put(rows.getObject(1, UUID.class),
                        (ObjectNode) EventJson.mapper().readTree(rows.getString(2)));
            }
            return events;
        }
    }

    private static void end(Connection connection, UUID id, long revision, Instant now, String body)
            throws SQLException {
        try (var statement = connection.prepareStatement("update event set revision = ?, phase = 'over',"
                + " updated_at = ?, body = ?::jsonb, memory = null where id = ?")) {
            statement.setLong(1, revision);
            setInstant(statement, 2, now);
            statement.setString(3, body);
            statement.setObject(4, id);
            statement.executeUpdate();
        }
    }

    /** Stores that the two are the same coin. A join that is stored already stays as it was. */
    public void link(CoinLink link) {
        EventStore.inTransaction(dataSource, connection -> {
            checkCurrent(connection);
            try (var statement = connection.prepareStatement(
                    "insert into coin_link (ticker, exchange, other_exchange, joined_at, price, other_price)"
                            + " values (?, ?, ?, ?, ?, ?) on conflict do nothing")) {
                statement.setString(1, link.ticker());
                statement.setString(2, link.exchange());
                statement.setString(3, link.otherExchange());
                setInstant(statement, 4, link.joinedAt());
                statement.setDouble(5, link.price());
                statement.setDouble(6, link.otherPrice());
                statement.executeUpdate();
            }
            return null;
        });
    }

    /** Replaces the scanner status. */
    public void heartbeat(ScannerStatus status) {
        EventStore.inTransaction(dataSource, connection -> {
            checkCurrent(connection);
            try (var statement = connection.prepareStatement(
                    "insert into scanner_status (id, body) values (1, ?::jsonb)"
                            + " on conflict (id) do update set body = excluded.body")) {
                statement.setString(1, EventJson.write(status));
                statement.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Advances the global revision by {@code count} and returns the first of the new ones. The row
     * stays locked until commit, so revisions become visible in order and a reader following them
     * never skips one.
     */
    private long reserveRevisions(Connection connection, int count) throws SQLException {
        try (var statement = connection.prepareStatement(
                "update publisher set revision = revision + ? where id = 1 and number = ? returning revision")) {
            statement.setInt(1, count);
            statement.setLong(2, number);
            try (var row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new StalePublisherException(number);
                }
                return row.getLong(1) - count + 1;
            }
        }
    }

    /** Locks the publisher row, so no newer publisher can claim the store before the commit. */
    private void checkCurrent(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("select 1 from publisher where number = ? for update")) {
            statement.setLong(1, number);
            try (var row = statement.executeQuery()) {
                if (!row.next()) {
                    throw new StalePublisherException(number);
                }
            }
        }
    }

    /** True for a new event, a phase or level change, or enough time since the last history row. */
    private static boolean needsHistory(Connection connection, Event event) throws SQLException {
        try (var statement = connection.prepareStatement(
                "select e.phase, e.level, r.at from event e"
                        + " left join lateral (select at from event_revision where event_id = e.id"
                        + " order by revision desc limit 1) r on true"
                        + " where e.id = ?")) {
            statement.setObject(1, event.id());
            try (var row = statement.executeQuery()) {
                if (!row.next()) {
                    return true;
                }
                OffsetDateTime last = row.getObject(3, OffsetDateTime.class);
                return last == null
                        || !row.getString(1).equals(text(event.phase()))
                        || !row.getString(2).equals(text(event.level()))
                        || Duration.between(last.toInstant(), event.updatedAt()).compareTo(HISTORY_INTERVAL) >= 0;
            }
        }
    }

    private static void upsert(Connection connection, Event event, String body, String memory)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                insert into event (id, revision, coin, level, phase, started_at, updated_at, on_page, body, memory)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                on conflict (id) do update set
                  revision = excluded.revision, coin = excluded.coin, level = excluded.level,
                  phase = excluded.phase, started_at = excluded.started_at,
                  updated_at = excluded.updated_at, on_page = excluded.on_page, body = excluded.body,
                  memory = excluded.memory
                """)) {
            statement.setObject(1, event.id());
            statement.setLong(2, event.revision());
            statement.setString(3, event.coin());
            statement.setString(4, text(event.level()));
            statement.setString(5, text(event.phase()));
            setInstant(statement, 6, event.startedAt());
            setInstant(statement, 7, event.updatedAt());
            statement.setBoolean(8, event.endReason() != EndReason.MERGED);
            statement.setString(9, body);
            statement.setString(10, memory);
            statement.executeUpdate();
        }
    }

    private static void addHistory(Connection connection, UUID id, long revision, Instant at, String body)
            throws SQLException {
        try (var statement = connection.prepareStatement(
                "insert into event_revision (event_id, revision, at, body) values (?, ?, ?, ?::jsonb)")) {
            statement.setObject(1, id);
            statement.setLong(2, revision);
            setInstant(statement, 3, at);
            statement.setString(4, body);
            statement.executeUpdate();
        }
    }

    static void setInstant(PreparedStatement statement, int index, Instant instant) throws SQLException {
        statement.setObject(index, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    /** The columns spell enum values as the JSON does. */
    private static String text(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}

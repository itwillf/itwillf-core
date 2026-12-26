package com.itwillf.store;

import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventStoreTest {

    private static final Instant START = Instant.parse("2026-12-25T10:00:00Z");
    private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    private String url;
    private HikariDataSource pool;
    private EventStore store;

    @BeforeEach
    void openStore() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new EventStore(pool);
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    @Test
    void eachClaimTakesTheNextPublisherNumber() {
        assertEquals(1, store.claim().number());
        assertEquals(2, store.claim().number());
    }

    @Test
    void aFailingRollbackDoesNotHideTheFailureThatCausedIt() {
        var rollbackFailure = new SQLException("the connection is gone");
        Connection broken = fake(Connection.class, method -> {
            if (method.equals("rollback")) {
                throw rollbackFailure;
            }
            return null;
        });
        DataSource dataSource = fake(DataSource.class, method -> broken);
        var sqlFailure = new SQLException("the statement failed");
        var bug = new IllegalStateException("a bug");

        var wrapped = assertThrows(StoreException.class, () -> EventStore.inTransaction(dataSource, connection -> {
            throw sqlFailure;
        }));
        var unwrapped = assertThrows(IllegalStateException.class,
                () -> EventStore.inTransaction(dataSource, connection -> {
                    throw bug;
                }));

        assertSame(sqlFailure, wrapped.getCause());
        assertSame(bug, unwrapped);
        assertArrayEquals(new Throwable[] {rollbackFailure}, sqlFailure.getSuppressed());
        assertArrayEquals(new Throwable[] {rollbackFailure}, bug.getSuppressed());
    }

    private interface Calls {
        Object call(String method) throws SQLException;
    }

    private static <T> T fake(Class<T> type, Calls calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> calls.call(method.getName())));
    }

    @Test
    void revisionsIncreaseAcrossEvents() {
        var publisher = store.claim();

        var first = publisher.publish(List.of(building(A, 0), building(B, 0)));
        var second = publisher.publish(List.of(building(A, 10)));

        assertEquals(List.of(1L, 2L), first.stream().map(Event::revision).toList());
        assertEquals(List.of(3L), second.stream().map(Event::revision).toList());
        assertEquals(3, store.currentRevision());
    }

    @Test
    void bodyCarriesItsOwnRevision() {
        store.claim().publish(List.of(building(A, 0)));

        StoredEvent stored = store.latest(1).get(0);

        assertEquals(A, stored.id());
        assertEquals(1, stored.revision());
        assertEquals(building(A, 0).withRevision(1), EventJson.readEvent(stored.json()));
    }

    @Test
    void anUpdateReplacesTheEvent() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        Event update = sample(A, Level.ALERT, Phase.PEAKING, 0, 10);

        publisher.publish(List.of(update));

        var latest = store.latest(50);
        assertEquals(1, latest.size());
        assertEquals(update.withRevision(2), EventJson.readEvent(latest.get(0).json()));
    }

    @Test
    void latestIsNewestStartFirst() {
        var publisher = store.claim();
        publisher.publish(List.of(
                sample(A, Level.MOVE, Phase.BUILDING, 0, 0),
                sample(B, Level.MOVE, Phase.BUILDING, 30, 30)));

        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 60)));

        assertEquals(List.of(B, A), ids(store.latest(50)));
        assertEquals(List.of(B), ids(store.latest(1)));
    }

    @Test
    void mergedLeavesLatestButIsReportedAsChanged() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0), building(B, 0)));

        publisher.publish(List.of(EventSamples.merged(A, "ABC", START, START.plusSeconds(10))));

        assertEquals(List.of(B), ids(store.latest(50)));
        assertEquals(List.of(A), ids(store.changedAfter(2, 50)));
    }

    @Test
    void anEventThatEndedForAnotherReasonStaysInLatest() {
        store.claim().publish(List.of(sample(A, Level.MOVE, Phase.OVER, 0, 10)));

        assertEquals(List.of(A), ids(store.latest(50)));
    }

    @Test
    void changedAfterReturnsOnlyTheLatestState() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        publisher.publish(List.of(building(B, 0)));
        publisher.publish(List.of(building(A, 10)));
        publisher.publish(List.of(building(A, 20)));

        var changed = store.changedAfter(0, 50);

        assertEquals(List.of(B, A), ids(changed));
        assertEquals(List.of(2L, 4L), changed.stream().map(StoredEvent::revision).toList());
        assertEquals(List.of(B), ids(store.changedAfter(0, 1)));
        assertEquals(List.of(), store.changedAfter(4, 50));
    }

    @Test
    void aStalePublisherCannotWrite() {
        var old = store.claim();
        store.claim();

        assertThrows(StalePublisherException.class, () -> old.publish(List.of(building(A, 0))));
        assertThrows(StalePublisherException.class, () -> old.heartbeat(status(0)));

        assertEquals(0, store.currentRevision());
        assertEquals(List.of(), store.latest(50));
        assertEquals(Optional.empty(), store.statusJson());
    }

    @Test
    void keepsHistoryForPhaseAndLevelChangesAndOncePerMinute() throws SQLException {
        var publisher = store.claim();

        publisher.publish(List.of(sample(A, Level.MOVE, Phase.BUILDING, 0, 0)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.BUILDING, 0, 10)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 20)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 30)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 85)));

        assertEquals("0 20 85", historyOffsets());

        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 90)));
        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 149)));
        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 150)));

        assertEquals("0 20 85 90 150", historyOffsets());
        assertEquals("1 3 5 6 8", query("select string_agg(revision::text, ' ' order by revision)"
                + " from event_revision where body ->> 'revision' = revision::text"));
    }

    @Test
    void historyIsKeptForEachEventSeparately() throws SQLException {
        var publisher = store.claim();

        publisher.publish(List.of(building(A, 0), building(B, 0), building(A, 10)));

        assertEquals("2", query("select count(*) from event_revision"));
    }

    @Test
    void returnsStoredJsonUnchangedInMeaning() throws SQLException {
        store.claim().publish(List.of(building(A, 0)));
        execute("""
                update event set body = body || '{"phase":"exploding","addedLater":1}'::jsonb""");

        for (var events : List.of(store.latest(50), store.changedAfter(0, 50))) {
            var body = EventJson.mapper().readTree(events.get(0).json());
            assertEquals("exploding", body.get("phase").asString());
            assertEquals(1, body.get("addedLater").asInt());
        }
    }

    @Test
    void statusIsEmptyBeforeTheFirstHeartbeat() {
        assertEquals(Optional.empty(), store.statusJson());
    }

    @Test
    void aHeartbeatReplacesTheStatus() {
        var publisher = store.claim();
        publisher.heartbeat(status(0));
        publisher.heartbeat(status(10));

        String json = store.statusJson().orElseThrow();

        assertEquals(status(10), EventJson.mapper().readValue(json, ScannerStatus.class));
        assertEquals(0, store.currentRevision());
    }

    @Test
    void aFailedPublishWritesNothing() throws SQLException {
        var publisher = store.claim();
        // PostgreSQL cannot store a NUL character, so the second event fails after the first is written.
        Event unstorable = EventSamples.pump(B, "A\u0000B", Level.MOVE, Phase.BUILDING, START, START);

        assertThrows(StoreException.class, () -> publisher.publish(List.of(building(A, 0), unstorable)));

        assertEquals(0, store.currentRevision());
        assertEquals(List.of(), store.latest(50));
        assertEquals("0", query("select count(*) from event_revision"));
    }

    @Test
    void eachWriteNotifiesListenersOnce() throws SQLException {
        var publisher = store.claim();
        try (Connection listener = Database.connect(url);
             var statement = listener.createStatement()) {
            statement.execute("listen itwillf");

            publisher.publish(List.of(building(A, 0), building(B, 0)));
            assertEquals(1, notifications(listener));

            publisher.heartbeat(status(0));
            assertEquals(1, notifications(listener));

            assertEquals(List.of(), publisher.publish(List.of()));
            store.claim();
            assertThrows(StalePublisherException.class,
                    () -> publisher.publish(List.of(building(A, 10))));
            assertEquals(0, notifications(listener));
            assertEquals(2, store.currentRevision());
        }
    }

    @Test
    void writingNeedsOnlyOneConnection() throws SQLException {
        var publisher = store.claim();
        Connection busy = pool.getConnection();
        try (busy) {
            publisher.publish(List.of(building(A, 0)));
            publisher.heartbeat(status(0));
        }
        assertEquals(1, store.currentRevision());
    }

    @Test
    void aDatabaseFailureIsAStoreException() {
        TestDatabase.cutOff(url);

        assertThrows(StoreException.class, () -> store.currentRevision());
        assertThrows(StoreException.class, () -> store.claim());
    }

    private static Event building(UUID id, int updatedAfter) {
        return sample(id, Level.MOVE, Phase.BUILDING, 0, updatedAfter);
    }

    private static Event sample(UUID id, Level level, Phase phase, int startedAfter, int updatedAfter) {
        return EventSamples.pump(id, "ABC", level, phase,
                START.plusSeconds(startedAfter), START.plusSeconds(updatedAfter));
    }

    private static ScannerStatus status(int after) {
        return new ScannerStatus(START.plusSeconds(after), 500,
                List.of(new ExchangeStatus("binance", true)));
    }

    private static List<UUID> ids(List<StoredEvent> events) {
        return events.stream().map(StoredEvent::id).toList();
    }

    /** How many notifications arrive; waits long enough for a committed one to be delivered. */
    private static int notifications(Connection listener) throws SQLException {
        var received = listener.unwrap(PGConnection.class).getNotifications(500);
        return received == null ? 0 : received.length;
    }

    private String historyOffsets() throws SQLException {
        return query("select string_agg(extract(epoch from at - timestamptz '" + START + "')::int::text,"
                + " ' ' order by revision) from event_revision");
    }

    private String query(String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}

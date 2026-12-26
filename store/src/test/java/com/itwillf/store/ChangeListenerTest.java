package com.itwillf.store;

import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.ServerSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangeListenerTest {

    private static final Instant START = Instant.parse("2026-12-25T10:00:00Z");

    private String url;
    private HikariDataSource pool;
    private Publisher publisher;
    private ChangeListener listener;

    @BeforeEach
    void openStore() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        publisher = new EventStore(pool).claim();
        listener = new ChangeListener(url);
    }

    @AfterEach
    void close() {
        listener.close();
        pool.close();
    }

    @Test
    void firstAwaitReturnsTrue() throws SQLException {
        assertTrue(listener.await(Duration.ofMillis(200)));
    }

    @Test
    void returnsTrueSoonAfterAPublish() throws SQLException {
        listener.await(Duration.ofMillis(200));

        publisher.publish(List.of(event()));

        assertNotifiedWithinASecond();
    }

    @Test
    void returnsTrueSoonAfterAHeartbeat() throws SQLException {
        listener.await(Duration.ofMillis(200));

        publisher.heartbeat(new ScannerStatus(START, 500, List.of(new ExchangeStatus("binance", true))));

        assertNotifiedWithinASecond();
    }

    @Test
    void returnsFalseWhenNothingHappens() throws SQLException {
        listener.await(Duration.ofMillis(200));

        assertFalse(listener.await(Duration.ofMillis(200)));
    }

    @Test
    void aZeroOrTinyTimeoutDoesNotBlock() throws SQLException {
        listener.await(Duration.ofMillis(200));

        for (var timeout : List.of(Duration.ZERO, Duration.ofNanos(1), Duration.ofMillis(-5))) {
            assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(2), () -> listener.await(timeout)));
        }
    }

    @Test
    void notificationsWaitingTogetherAreOneWakeUp() throws Exception {
        listener.await(Duration.ofMillis(200));
        for (int i = 0; i < 3; i++) {
            publisher.publish(List.of(event()));
        }
        Thread.sleep(500); // lets all three reach the listening connection

        assertTrue(listener.await(Duration.ofSeconds(5)));
        assertFalse(listener.await(Duration.ofMillis(300)));
    }

    @Test
    void aStaleWriteNotifiesNobody() throws SQLException {
        listener.await(Duration.ofMillis(200));
        new EventStore(pool).claim();

        assertThrows(StalePublisherException.class, () -> publisher.publish(List.of(event())));

        assertFalse(listener.await(Duration.ofMillis(300)));
    }

    @Test
    void recoversAfterTheDatabaseComesBack() throws SQLException {
        listener.await(Duration.ofMillis(200));

        TestDatabase.cutOff(url);
        assertThrows(SQLException.class, () -> listener.await(Duration.ofSeconds(5)));
        assertThrows(SQLException.class, () -> listener.await(Duration.ofSeconds(5)));
        TestDatabase.restore(url);
        pool.getHikariPoolMXBean().softEvictConnections(); // the publisher's were cut off too

        assertTrue(listener.await(Duration.ofSeconds(5)));
        publisher.publish(List.of(event()));
        assertNotifiedWithinASecond();
    }

    @Test
    void replacesAConnectionOlderThanNineMinutes() throws Exception {
        var nanos = new AtomicLong();
        listener.close();
        listener = new ChangeListener(url, nanos::get, ChangeListener.MAX_AGE);
        listener.await(Duration.ofMillis(200));

        nanos.set(Duration.ofMinutes(9).toNanos() - 1);
        assertFalse(listener.await(Duration.ofMillis(200)));
        nanos.set(Duration.ofMinutes(9).toNanos());
        assertTrue(listener.await(Duration.ofMillis(200)));

        assertOneListeningSession();
        // The new connection has its own nine minutes, and listens.
        assertFalse(listener.await(Duration.ofMillis(200)));
        publisher.publish(List.of(event()));
        assertNotifiedWithinASecond();
    }

    @Test
    void givesUpOnASilentServer() throws IOException {
        // The backlog completes the TCP handshake; nothing ever answers.
        try (var server = new ServerSocket(0)) {
            listener.close();
            listener = new ChangeListener("postgresql://u:p@localhost:" + server.getLocalPort() + "/db");

            assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(SQLException.class, () -> listener.await(Duration.ofMillis(200))));
        }
    }

    // A URL may set a socket timeout shorter than the wait; this keeps the test quick.
    @Test
    void aWaitMayOutlastTheSocketTimeout() throws SQLException {
        listener.close();
        listener = new ChangeListener(url + "?socketTimeout=1");
        listener.await(Duration.ofMillis(200));

        for (var timeout : List.of(Duration.ofMillis(200), Duration.ofMillis(2500))) {
            long start = System.nanoTime();
            assertFalse(listener.await(timeout));
            var took = Duration.ofNanos(System.nanoTime() - start);
            assertTrue(took.compareTo(timeout.minusMillis(50)) >= 0, took.toString());
        }
        publisher.publish(List.of(event()));
        assertNotifiedWithinASecond();
    }

    @Test
    void closingDuringAReplacementDoesNotDialAgain() throws SQLException {
        var replacing = new AtomicBoolean();
        listener.close();
        listener = new ChangeListener(url, () -> {
            if (!replacing.get()) {
                return 0;
            }
            listener.close(); // lands after await has checked for it
            return ChangeListener.MAX_AGE.toNanos();
        }, ChangeListener.MAX_AGE);
        listener.await(Duration.ofMillis(200));
        TestDatabase.cutOff(url); // so that dialling would fail with an error of its own
        replacing.set(true);

        var error = assertThrows(SQLException.class, () -> listener.await(Duration.ofMillis(200)));
        assertEquals("The change listener is closed", error.getMessage());
    }

    @Test
    void closeEndsAWaitingAwait() throws Exception {
        listener.await(Duration.ofMillis(200));
        var waiting = new CompletableFuture<Boolean>();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                waiting.complete(listener.await(Duration.ofSeconds(60)));
            } catch (Throwable e) {
                waiting.completeExceptionally(e);
            }
        });
        Thread.sleep(300); // lets the thread start waiting

        listener.close();

        var error = assertThrows(ExecutionException.class, () -> waiting.get(2, TimeUnit.SECONDS));
        assertInstanceOf(SQLException.class, error.getCause());
    }

    @Test
    void awaitAfterCloseThrowsAndDoesNotReconnect() throws SQLException {
        listener.close();
        assertThrows(SQLException.class, () -> listener.await(Duration.ofMillis(200)));

        listener = new ChangeListener(url);
        listener.await(Duration.ofMillis(200));
        listener.close();
        listener.close();

        var error = assertThrows(SQLException.class, () -> listener.await(Duration.ofMillis(200)));
        assertEquals("The change listener is closed", error.getMessage());
    }

    private void assertNotifiedWithinASecond() throws SQLException {
        long start = System.nanoTime();
        assertTrue(listener.await(Duration.ofSeconds(5)));
        var took = Duration.ofNanos(System.nanoTime() - start);
        assertTrue(took.compareTo(Duration.ofSeconds(1)) < 0, took.toString());
    }

    // A closed connection's session takes a moment to leave the server's list. The pauses keep the
    // loop from allocating so much that a collection closes a leaked connection for us.
    private void assertOneListeningSession() throws Exception {
        String sql = "select count(*) from pg_stat_activity"
                + " where datname = current_database() and query = 'listen itwillf'";
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        int sessions;
        do {
            try (var connection = pool.getConnection();
                 var statement = connection.createStatement();
                 var row = statement.executeQuery(sql)) {
                row.next();
                sessions = row.getInt(1);
            }
            Thread.sleep(100);
        } while (sessions != 1 && System.nanoTime() < deadline);
        assertEquals(1, sessions);
    }

    private static Event event() {
        return EventSamples.pump(UUID.fromString("00000000-0000-0000-0000-00000000000a"), "ABC",
                Level.MOVE, Phase.BUILDING, START, START);
    }
}

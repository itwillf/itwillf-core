package com.itwillf.store;

import com.itwillf.store.testing.TestDatabase;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseTest {

    // Fly gives postgresql:// URLs, JDBC needs jdbc:postgresql:// plus user and password.
    @Test
    void readsAFlyUrl() {
        var s = Database.parse("postgresql://fly-user:p%40%2Fx@direct.abc.flympg.net/fly-db?sslmode=require");

        assertEquals("jdbc:postgresql://direct.abc.flympg.net/fly-db?sslmode=require", s.jdbcUrl());
        assertEquals("fly-user", s.user());
        assertEquals("p@/x", s.password());
    }

    @Test
    void acceptsThePostgresSchemeAndAPort() {
        var s = Database.parse("postgres://u:p@localhost:5433/db");

        assertEquals("jdbc:postgresql://localhost:5433/db", s.jdbcUrl());
        assertEquals("u", s.user());
        assertEquals("p", s.password());
    }

    @Test
    void keepsAPlusInThePassword() {
        assertEquals("a+b c", Database.parse("postgresql://u:a+b%20c@h/db").password());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "mysql://u:secret@h/db",
            "postgresql://u:secret@h/a db",
            "postgresql://u:secret%zz@h/db",
            "postgresql://u:secret@bad_host:x/db",
            "u:secret@h/db",
            "postgresql://u:secret@h:65536/db",
    })
    void errorDoesNotShowThePassword(String url) {
        var error = assertThrows(IllegalArgumentException.class, () -> Database.parse(url));

        var trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        assertFalse(trace.toString().contains("secret"), trace.toString());
    }

    @Test
    void settingsDoNotPrintThePassword() {
        assertFalse(Database.parse("postgresql://u:secret@h/db").toString().contains("secret"));
    }

    @Test
    void opensWhileTheDatabaseIsDown() {
        try (var pool = Database.open("postgresql://u:p@localhost:1/db", 2)) {
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(SQLException.class, pool::getConnection));
        }
    }

    // Hikari ignores the idle timeout, and warns, in a pool that always keeps its full size.
    @Test
    void idleConnectionsAreLetGo() {
        try (var pool = Database.open("postgresql://u:p@localhost:1/db", 2)) {
            assertEquals(0, pool.getMinimumIdle());
        }
    }

    @Test
    void aPoolGivesUpOnASilentServer() throws IOException {
        try (var server = new ServerSocket(0);
             var pool = Database.open("postgresql://u:p@localhost:" + server.getLocalPort() + "/db", 2)) {
            assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(SQLException.class, pool::getConnection));
        }
    }

    @Test
    void connectionsStopReadingAfterTenSeconds() throws SQLException {
        String url = TestDatabase.freshUrl();
        try (var pool = Database.open(url, 1);
             Connection pooled = pool.getConnection();
             Connection direct = Database.connect(url)) {
            assertEquals(10_000, pooled.getNetworkTimeout());
            assertEquals(10_000, direct.getNetworkTimeout());
        }
    }

    @Test
    void aLimitInTheUrlWins() throws SQLException {
        String url = TestDatabase.freshUrl() + "?socketTimeout=30";
        try (var pool = Database.open(url, 1);
             Connection pooled = pool.getConnection();
             Connection direct = Database.connect(url)) {
            assertEquals(30_000, pooled.getNetworkTimeout());
            assertEquals(30_000, direct.getNetworkTimeout());
        }
    }

    @Test
    void cutOffBreaksOpenAndNewConnectionsUntilRestored() throws SQLException {
        String url = TestDatabase.freshUrl();
        try (var pool = Database.open(url, 1); Connection direct = Database.connect(url)) {
            try (Connection pooled = pool.getConnection()) {
                assertTrue(answers(pooled));
            }

            TestDatabase.cutOff(url);

            assertThrows(SQLException.class, () -> answers(direct));
            assertThrows(SQLException.class, () -> Database.connect(url).close());
            assertThrows(SQLException.class, () -> {
                try (Connection pooled = pool.getConnection()) {
                    answers(pooled);
                }
            });

            TestDatabase.restore(url);

            try (Connection pooled = pool.getConnection()) {
                assertTrue(answers(pooled));
            }
        }
    }

    /** After a failover the old connections may lead to a server that will never take a write again. */
    @Test
    void aConnectionThatMayNotWriteIsReplaced() throws SQLException {
        String url = TestDatabase.freshUrl();
        TestDatabase.readOnly(url, true);
        try (var pool = Database.open(url, 1)) {
            var store = new EventStore(pool);
            assertThrows(StoreException.class, store::claim);

            TestDatabase.readOnly(url, false);

            assertEquals(1, store.claim().number());
        }
    }

    private static boolean answers(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var row = statement.executeQuery("select 1")) {
            return row.next();
        }
    }
}

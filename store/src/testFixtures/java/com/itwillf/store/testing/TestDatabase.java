package com.itwillf.store.testing;

import com.itwillf.store.Database;
import com.itwillf.store.Migrations;
import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Real PostgreSQL for tests: one container for the whole test JVM, a database of its own per caller. */
public final class TestDatabase {

    private static final AtomicInteger DATABASES = new AtomicInteger();

    private TestDatabase() {
    }

    /** The URL of a new, migrated, empty database. */
    public static String freshUrl() {
        String name = "test_" + DATABASES.incrementAndGet();
        asAdmin(statement -> statement.execute("create database " + name));
        String url = url(name);
        try (var pool = Database.open(url, 2)) {
            Migrations.run(pool);
        }
        return url;
    }

    /** Ends the open connections to this database and refuses new ones, as an outage would. */
    public static void cutOff(String url) {
        String name = name(url);
        asAdmin(statement -> {
            statement.execute("alter database " + name + " allow_connections false");
            endConnections(statement, name);
        });
    }

    /** Undoes {@link #cutOff}. */
    public static void restore(String url) {
        asAdmin(statement -> statement.execute("alter database " + name(url) + " allow_connections true"));
    }

    /**
     * Whether this database only answers reads, as a server does that is no longer the primary. Applies
     * to new connections. Ends the open ones only when it becomes read-only.
     */
    public static void readOnly(String url, boolean readOnly) {
        String name = name(url);
        asAdmin(statement -> {
            statement.execute("alter database " + name + " set default_transaction_read_only = " + readOnly);
            if (readOnly) {
                endConnections(statement, name);
            }
        });
    }

    private static void endConnections(Statement statement, String name) throws SQLException {
        // The timeout makes each call wait until that connection is really gone.
        statement.execute("select pg_terminate_backend(pid, 5000) from pg_stat_activity"
                + " where datname = '" + name + "'");
    }

    private static String name(String url) {
        return URI.create(url).getPath().substring(1);
    }

    private static String url(String database) {
        PostgreSQLContainer server = Server.CONTAINER;
        return "postgresql://" + server.getUsername() + ":" + server.getPassword()
                + "@" + server.getHost() + ":" + server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
                + "/" + database;
    }

    private static void asAdmin(SqlAction action) {
        try (Connection connection = Database.connect(url(Server.CONTAINER.getDatabaseName()));
             Statement statement = connection.createStatement()) {
            action.run(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("Test database command failed", e);
        }
    }

    private interface SqlAction {
        void run(Statement statement) throws SQLException;
    }

    /** Started on first use. Testcontainers removes it when the JVM exits. */
    private static final class Server {
        static final PostgreSQLContainer CONTAINER = start();

        private static PostgreSQLContainer start() {
            var container = new PostgreSQLContainer("postgres:17-alpine");
            container.start();
            return container;
        }
    }
}

package com.itwillf.store;

import com.itwillf.store.testing.TestDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class MigrationsTest {

    @Test
    void runningTwiceChangesNothing() throws SQLException {
        String url = TestDatabase.freshUrl();
        try (var pool = Database.open(url, 2)) {
            try (Connection connection = pool.getConnection(); var statement = connection.createStatement()) {
                statement.execute("update publisher set number = 7, revision = 9");
            }

            Migrations.run(pool);

            assertEquals("4", query(url, "select count(*) from flyway_schema_history"));
            assertEquals("1 7 9", query(url, "select concat_ws(' ', id, number, revision) from publisher"));
        }
    }

    @Test
    void startsWithOnePublisherRow() throws SQLException {
        assertEquals("1 0 0", query(TestDatabase.freshUrl(),
                "select string_agg(concat_ws(' ', id, number, revision), ',') from publisher"));
    }

    @Test
    void waitsForADatabaseThatIsWakingUp() throws Exception {
        String url = TestDatabase.freshUrl();
        try (Connection connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute("drop table bar_chunk");
            statement.execute("alter table event drop column memory");
            statement.execute("drop table coin_link");
            statement.execute("delete from flyway_schema_history where version in ('2', '3', '4')");
        }
        TestDatabase.cutOff(url);

        var migration = CompletableFuture.runAsync(() -> Migrations.run(url));
        Thread.sleep(3_000);
        assertFalse(migration.isDone());
        TestDatabase.restore(url);

        migration.get(30, TimeUnit.SECONDS);
        assertEquals("0", query(url, "select count(*) from bar_chunk"));
    }

    @Test
    void givesUpOnADatabaseThatStaysDown() {
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> assertThrows(StoreException.class,
                () -> Migrations.run("postgresql://u:p@localhost:1/db", Duration.ofSeconds(1))));
    }

    @Test
    void allowsASlowMigration() throws SQLException {
        try (var pool = Migrations.openPool(TestDatabase.freshUrl()); Connection connection = pool.getConnection()) {
            assertEquals(600_000, connection.getNetworkTimeout());
            assertEquals(2, pool.getMaximumPoolSize());
        }
    }

    private static String query(String url, String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}

package com.itwillf.store;

import com.itwillf.store.testing.TestDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MigrationsTest {

    @Test
    void runningTwiceChangesNothing() throws SQLException {
        String url = TestDatabase.freshUrl();
        try (var pool = Database.open(url, 2)) {
            try (Connection connection = pool.getConnection(); var statement = connection.createStatement()) {
                statement.execute("update publisher set number = 7, revision = 9");
            }

            Migrations.run(pool);

            assertEquals("1", query(url, "select count(*) from flyway_schema_history"));
            assertEquals("1 7 9", query(url, "select concat_ws(' ', id, number, revision) from publisher"));
        }
    }

    @Test
    void startsWithOnePublisherRow() throws SQLException {
        assertEquals("1 0 0", query(TestDatabase.freshUrl(),
                "select string_agg(concat_ws(' ', id, number, revision), ',') from publisher"));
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

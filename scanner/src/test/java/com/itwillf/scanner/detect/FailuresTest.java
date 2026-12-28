package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.itwillf.store.StoreException;
import com.itwillf.store.testing.TestDatabase;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FailuresTest {

    /** Whatever the server says while it lets nobody in. Here that is state 55000. */
    @Test
    void noConnectionIsAnOutage() {
        String url = TestDatabase.freshUrl();
        TestDatabase.cutOff(url);
        try (var pool = Database.open(url, 1)) {
            StoreException failure = assertThrows(StoreException.class, () -> new EventStore(pool).claim());
            assertTrue(Failures.isOutage(failure), Failures.describe(failure));
        } finally {
            TestDatabase.restore(url);
        }
    }

    /** A failure of the driver names the host and port. */
    @Test
    void describesADatabaseFailureWithoutItsWords() {
        var cause = new SQLException("Connection to db.internal:5432 refused", "08001");

        assertEquals("SQLException, state 08001", Failures.describe(cause));
        assertEquals("SQLException, state 08001", Failures.describe(new StoreException(cause)));
        assertEquals("SQLException, state 08001", Failures.describe(new IllegalStateException(cause)));
        assertEquals("java.lang.IllegalStateException: a?b", Failures.describe(new IllegalStateException("a\nb")));
    }

    @ParameterizedTest
    @CsvSource({"08006, true", "57P01, true", "25006, true", "53300, true", "40001, true", ", true",
            "22P05, false", "23505, false", "42703, false"})
    void theStateTellsAnOutageFromARejection(String state, boolean outage) {
        assertEquals(outage, Failures.isOutage(new StoreException(new SQLException("made up", state))));
    }
}

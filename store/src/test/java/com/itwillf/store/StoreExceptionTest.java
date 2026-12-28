package com.itwillf.store;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class StoreExceptionTest {

    private final SQLException ofDatabase = new SQLException("Connection to db.internal:5432 refused", "08001");

    @Test
    void aFailureThatIsNotTheDatabasesKeepsItsTrace() {
        var failure = new IllegalStateException("unexpected", new NullPointerException());

        assertSame(failure, StoreException.traceOf(failure));
    }

    @Test
    void aTraceThatWouldNameTheHostIsLeftOut() {
        assertNull(StoreException.traceOf(ofDatabase));
        assertNull(StoreException.traceOf(new IllegalStateException(new StoreException(ofDatabase))));
        // As when the rollback after another failure fails too.
        var failure = new IllegalStateException("outer", new IllegalStateException("inner"));
        failure.getCause().addSuppressed(ofDatabase);
        assertNull(StoreException.traceOf(failure));
    }
}

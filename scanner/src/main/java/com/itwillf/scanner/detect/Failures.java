package com.itwillf.scanner.detect;

import com.itwillf.store.StoreException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;

/** Failures in words for the log. */
public final class Failures {

    /** Classes of SQLState: connection, operator intervention, resources, serialization. */
    private static final List<String> PASSING = List.of("08", "57", "53", "40");

    private Failures() {
    }

    /** Leaves out what a database says, because that can name its address or quote what was stored. */
    public static String describe(Throwable failure) {
        if (failure instanceof StoreException && failure.getCause() != null) {
            Throwable cause = failure.getCause();
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            String kind = cause.getClass().getSimpleName();
            return cause instanceof SQLException sql && sql.getSQLState() != null
                    ? kind + ", state " + sql.getSQLState() : kind;
        }
        return printable(failure.toString());
    }

    /**
     * Whether the database could not be reached or could not work, so that the same may succeed
     * later. Otherwise it did not accept what it was given.
     */
    static boolean isOutage(StoreException failure) {
        // The pool throws the transient one if it gets no connection, with the state of whatever
        // was the reason, such as a refused login.
        if (!(failure.getCause() instanceof SQLException cause) || cause.getSQLState() == null
                || cause instanceof SQLTransientConnectionException) {
            return true;
        }
        String state = cause.getSQLState();
        return PASSING.stream().anyMatch(state::startsWith);
    }

    /** What an exchange sends is untrusted: no control characters or broken surrogates in the log. */
    public static String printable(String text) {
        return text.replaceAll("\\p{C}", "?");
    }
}

package com.itwillf.store;

import java.sql.SQLException;
import java.util.Arrays;

/** A read or write of the store failed. */
public class StoreException extends RuntimeException {

    public StoreException(String message) {
        super(message);
    }

    public StoreException(Throwable cause) {
        super("Database operation failed", cause);
    }

    /**
     * Any failure in words for the log. Of one that came from the database only the kind and the
     * SQLState, because what a database or its driver says can name its host and port or quote what
     * was stored.
     */
    public static String describe(Throwable failure) {
        boolean ofDatabase = false;
        Throwable root = failure;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            ofDatabase |= cause instanceof SQLException;
            root = cause;
        }
        if (!ofDatabase) {
            return failure.toString();
        }
        String kind = root.getClass().getSimpleName();
        return root instanceof SQLException sql && sql.getSQLState() != null
                ? kind + ", state " + sql.getSQLState() : kind;
    }

    /**
     * What to log as the exception beside {@link #describe}: the failure itself, so that something
     * unexpected can be found, or null if its trace would have the words of a database.
     */
    public static Throwable traceOf(Throwable failure) {
        return hasDatabaseWords(failure) ? null : failure;
    }

    /** Also in what is suppressed, such as a failed rollback, because a trace prints that too. */
    private static boolean hasDatabaseWords(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException
                    || Arrays.stream(cause.getSuppressed()).anyMatch(StoreException::hasDatabaseWords)) {
                return true;
            }
        }
        return false;
    }
}

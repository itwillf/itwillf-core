package com.itwillf.scanner.detect;

import com.itwillf.store.StoreException;
import java.sql.SQLException;

/** Failures in words for the log. */
final class Failures {

    private Failures() {
    }

    /** Leaves out what a database says, because that can name its address or quote what was stored. */
    static String describe(Throwable failure) {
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

    /** What an exchange sends is untrusted: no control characters or broken surrogates in the log. */
    static String printable(String text) {
        return text.replaceAll("\\p{C}", "?");
    }
}

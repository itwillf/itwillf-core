package com.itwillf.store;

/** A read or write of the store failed. */
public class StoreException extends RuntimeException {

    public StoreException(String message) {
        super(message);
    }

    public StoreException(Throwable cause) {
        super("Database operation failed", cause);
    }
}

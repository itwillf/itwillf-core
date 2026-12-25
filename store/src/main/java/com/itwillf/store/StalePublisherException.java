package com.itwillf.store;

/** A newer publisher has claimed the store, so this one must stop writing. */
public class StalePublisherException extends StoreException {

    public StalePublisherException(long number) {
        super("Publisher " + number + " has been replaced by a newer one");
    }
}

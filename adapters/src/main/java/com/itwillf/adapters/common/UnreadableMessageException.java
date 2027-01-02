package com.itwillf.adapters.common;

import java.io.IOException;

/** A message that makes no sense, and the pair it is about, if that is known. */
public final class UnreadableMessageException extends IOException {

    private final String symbol;

    /** {@code symbol} is null if the message does not say it. {@code cause} may be null too. */
    public UnreadableMessageException(String message, String symbol, Throwable cause) {
        super(message, cause);
        this.symbol = symbol;
    }

    public String symbol() {
        return symbol;
    }
}

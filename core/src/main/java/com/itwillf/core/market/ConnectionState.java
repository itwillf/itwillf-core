package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

/** Whether one connection to an exchange is up. */
public record ConnectionState(String exchange, int connection, boolean up) {

    public ConnectionState {
        requireNonNull(exchange, "exchange");
    }
}

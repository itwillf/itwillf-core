package com.itwillf.core.status;

import static java.util.Objects.requireNonNull;

/** Whether the scanner is receiving data from one exchange. */
public record ExchangeStatus(String exchange, boolean up) {

    public ExchangeStatus {
        requireNonNull(exchange, "exchange");
    }
}

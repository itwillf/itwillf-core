package com.itwillf.core.coin;

import static java.util.Objects.requireNonNull;

import java.time.Instant;

/**
 * That a ticker is the same coin on two exchanges. {@code exchange} comes before
 * {@code otherExchange} in the alphabet. Prices in dollars when they were joined.
 */
public record CoinLink(String ticker, String exchange, String otherExchange, Instant joinedAt,
                       double price, double otherPrice) {

    public CoinLink {
        requireNonNull(ticker, "ticker");
        requireNonNull(exchange, "exchange");
        requireNonNull(otherExchange, "otherExchange");
        requireNonNull(joinedAt, "joinedAt");
    }
}

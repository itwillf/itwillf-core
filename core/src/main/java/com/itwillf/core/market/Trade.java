package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

/** One executed trade. {@code timeMs} is epoch milliseconds from the exchange. */
public record Trade(String exchange, String symbol, double price, double quantity,
                    Side takerSide, long timeMs, long id) {

    public Trade {
        requireNonNull(exchange, "exchange");
        requireNonNull(symbol, "symbol");
        requireNonNull(takerSide, "takerSide");
    }
}

package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

/** One executed trade. {@code timeMs} is epoch milliseconds from the exchange. */
public record Trade(String exchange, String symbol, double price, double quantity,
                    Side takerSide, long timeMs, long id) {

    public Trade {
        requireNonNull(exchange, "exchange");
        requireNonNull(symbol, "symbol");
        requireNonNull(takerSide, "takerSide");
        requirePositive(price, "price");
        requirePositive(quantity, "quantity");
    }

    private static void requirePositive(double value, String name) {
        if (!Double.isFinite(value) || value <= 0) {
            throw new IllegalArgumentException(name + " must be finite and above 0: " + value);
        }
    }
}

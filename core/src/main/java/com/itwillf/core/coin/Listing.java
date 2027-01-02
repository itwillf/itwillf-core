package com.itwillf.core.coin;

import static java.util.Objects.requireNonNull;

/** A ticker on one exchange, after renames: ("bybit", "XYZ"); also ("binance", "USDT/TRY"). */
public record Listing(String exchange, String ticker) {

    public Listing {
        requireNonNull(exchange, "exchange");
        requireNonNull(ticker, "ticker");
    }

    /** "XYZ" on Binance and "bybit:XYZ" elsewhere, which is how events are stored. */
    public static String key(String exchange, String name) {
        // Binance's have no prefix: that is how they were stored before there was a second exchange
        return exchange.equals("binance") ? name : exchange + ":" + name;
    }
}

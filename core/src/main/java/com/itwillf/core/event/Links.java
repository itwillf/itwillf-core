package com.itwillf.core.event;

import com.itwillf.core.market.Instrument;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Addresses of pages about a pair. Symbols are untrusted text and may be non-ASCII. */
final class Links {

    private Links() {
    }

    static String trade(Instrument pair) {
        if (pair.exchange().equals("bybit")) {
            return "https://www.bybit.com/en/trade/spot/" + encode(pair.base()) + "/" + encode(pair.quote());
        }
        return "https://www.binance.com/en/trade/" + encode(pair.base()) + "_"
                + encode(pair.quote()) + "?type=spot";
    }

    static String chart(Instrument pair) {
        return "https://www.tradingview.com/chart/?symbol=" + pair.exchange().toUpperCase(Locale.ROOT) + ":"
                + encode(pair.symbol());
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

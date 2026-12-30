package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Instrument;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class LinksTest {

    @Test
    void ordinaryPair() {
        var pair = new Instrument("binance", "XYZUSDT", "XYZ", "USDT");

        assertEquals("https://www.binance.com/en/trade/XYZ_USDT?type=spot", Links.trade(pair));
        assertEquals("https://www.tradingview.com/chart/?symbol=BINANCE:XYZUSDT",
                Links.chart(pair));
    }

    @Test
    void symbolsAreEncoded() {
        var pair = new Instrument("binance", "币安人生USDT", "币安人生", "USDT");
        String coin = "%E5%B8%81%E5%AE%89%E4%BA%BA%E7%94%9F";

        assertEquals("https://www.binance.com/en/trade/" + coin + "_USDT?type=spot",
                Links.trade(pair));
        assertEquals("https://www.tradingview.com/chart/?symbol=BINANCE:" + coin + "USDT",
                Links.chart(pair));
        for (String url : new String[] {Links.trade(pair), Links.chart(pair)}) {
            assertTrue(StandardCharsets.US_ASCII.newEncoder().canEncode(url));
            assertEquals(url, URI.create(url).toASCIIString());
        }
    }

    @Test
    void pairsOnBybit() {
        var pair = new Instrument("bybit", "XYZUSDT", "XYZ", "USDT");
        var chinese = new Instrument("bybit", "币安人生USDT", "币安人生", "USDT");
        String coin = "%E5%B8%81%E5%AE%89%E4%BA%BA%E7%94%9F";

        assertEquals("https://www.bybit.com/en/trade/spot/XYZ/USDT", Links.trade(pair));
        assertEquals("https://www.tradingview.com/chart/?symbol=BYBIT:XYZUSDT", Links.chart(pair));
        assertEquals("https://www.bybit.com/en/trade/spot/" + coin + "/USDT", Links.trade(chinese));
        assertEquals("https://www.tradingview.com/chart/?symbol=BYBIT:" + coin + "USDT",
                Links.chart(chinese));
    }

    @Test
    void aSymbolCannotChangeTheAddress() {
        var pair = new Instrument("binance", "A &#", "A/../?b", "C D&#");

        assertEquals("https://www.binance.com/en/trade/A%2F..%2F%3Fb_C%20D%26%23?type=spot",
                Links.trade(pair));
        assertEquals("https://www.tradingview.com/chart/?symbol=BINANCE:A%20%26%23",
                Links.chart(pair));
    }
}

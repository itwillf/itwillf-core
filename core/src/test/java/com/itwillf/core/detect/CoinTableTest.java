package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.CoinTable.Tracker;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CoinTableTest {

    private final CoinTable coins = new CoinTable(
            Set.of("USDT", "USDC"), Set.of("EUR", "PAXG"), Set.of("AAPLB", "QQQB"),
            Map.of("WBTC", new Tracker("BTC", 1), "SQQQB", new Tracker("QQQB", -3)),
            Map.of("1000CAT", new Rename("CAT", 1_000)));

    @Test
    void trackersAreComparedWithTheirCoin() {
        assertEquals(new Reference.Coin("BTC", 1), coins.referenceOf("WBTC"));
        assertEquals(new Reference.Coin("QQQB", -3), coins.referenceOf("SQQQB"));
    }

    @Test
    void stocksAreComparedWithStocks() {
        assertEquals(new Reference.Stocks(), coins.referenceOf("AAPLB"));
        assertEquals(new Reference.Stocks(), coins.referenceOf("QQQB"));
    }

    @Test
    void whatDoesNotFollowTheMarketIsComparedWithNothing() {
        for (String base : new String[] {"USDC", "EUR", "PAXG", "BTC", "ETH"}) {
            assertEquals(new Reference.Nothing(), coins.referenceOf(base), base);
        }
    }

    @Test
    void aRenamedCoinHasAnotherTickerAndUnits() {
        assertEquals("CAT", coins.ticker("1000CAT"));
        assertEquals(1_000, coins.units("1000CAT"));
        // Never guessed from the name.
        for (String base : new String[] {"BTC", "CAT", "1000SATS"}) {
            assertEquals(base, coins.ticker(base));
            assertEquals(1, coins.units(base));
        }
    }

    @Test
    void everythingElseIsComparedWithTheCryptoMarket() {
        for (String base : new String[] {"JUP", "ARB", "SHIB", "币安人生", "NEVERSEEN"}) {
            assertEquals(new Reference.CryptoMarket(), coins.referenceOf(base), base);
        }
    }
}

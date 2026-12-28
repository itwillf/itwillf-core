package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Instrument;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class UsdRatesTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final Instrument BTC_USDT = pair("BTC", "USDT");
    private static final Instrument BTC_USDC = pair("BTC", "USDC");
    private static final Instrument XYZ_BTC = pair("XYZ", "BTC");
    private static final Instrument USDT_TRY = pair("USDT", "TRY");
    private static final Instrument USDC_TRY = pair("USDC", "TRY");
    private static final Instrument USDC_USDT = pair("USDC", "USDT");

    private final UsdRates rates = new UsdRates(Set.of("USDT", "USDC"));

    @Test
    void aCoinAsQuoteIsPricedByItsLargestDollarPair() {
        rates.choose(Map.of(XYZ_BTC, 9e9, BTC_USDT, 5e6, BTC_USDC, 4e6));
        rates.price(BTC_USDT, 50_000, NOW);
        rates.price(BTC_USDC, 49_000, NOW);
        rates.price(XYZ_BTC, 0.001, NOW);

        assertEquals(50_000, rates.rate("BTC", NOW));
        assertFalse(rates.isInverseSource(BTC_USDT));
    }

    @Test
    void aCurrencyWithoutADollarPairIsPricedByTheLargestPairOfADollarInIt() {
        rates.choose(Map.of(USDT_TRY, 5e6, USDC_TRY, 4e6));
        rates.price(USDT_TRY, 40, NOW);
        rates.price(USDC_TRY, 50, NOW);

        assertEquals(1.0 / 40, rates.rate("TRY", NOW));
        assertTrue(rates.isInverseSource(USDT_TRY));
        assertFalse(rates.isInverseSource(USDC_TRY));
    }

    @Test
    void aDollarPairComesBeforeALargerInverseOne() {
        Instrument eurUsdt = pair("EUR", "USDT");
        Instrument usdcEur = pair("USDC", "EUR");
        rates.choose(Map.of(eurUsdt, 1.0, usdcEur, 9e9));
        rates.price(eurUsdt, 1.25, NOW);
        rates.price(usdcEur, 0.5, NOW);

        assertEquals(1.25, rates.rate("EUR", NOW));
        assertFalse(rates.isInverseSource(usdcEur));
    }

    @Test
    void aRateIsGoodFor60Seconds() {
        rates.choose(Map.of(XYZ_BTC, 1.0, BTC_USDT, 1.0));
        assertEquals(Double.NaN, rates.rate("BTC", NOW));
        rates.price(BTC_USDT, 50_000, NOW);

        assertEquals(50_000, rates.rate("BTC", NOW + 60_000));
        assertEquals(Double.NaN, rates.rate("BTC", NOW + 61_000));
    }

    @Test
    void aQuoteWithoutASourceHasNoRate() {
        rates.choose(Map.of(XYZ_BTC, 1.0));
        rates.price(XYZ_BTC, 0.001, NOW);

        assertEquals(Double.NaN, rates.rate("BTC", NOW));
        assertEquals(Double.NaN, rates.rate("NEVERSEEN", NOW));
    }

    @Test
    void aDollarAsQuoteIsAlwaysOne() {
        rates.choose(Map.of(USDC_USDT, 1.0, BTC_USDC, 1.0));
        rates.price(USDC_USDT, 0.97, NOW);

        assertEquals(1, rates.rate("USDC", NOW));
        assertEquals(1, rates.rate("USDT", NOW + 3_600_000));
        assertFalse(rates.isInverseSource(USDC_USDT));
    }

    @Test
    void theSecondWithoutTradesDoesNotSpoilTheRate() {
        rates.choose(Map.of(USDT_TRY, 1.0));
        rates.price(USDT_TRY, 40, NOW);
        rates.price(USDT_TRY, 0, NOW + 1_000);

        assertEquals(1.0 / 40, rates.rate("TRY", NOW + 1_000));
    }

    @Test
    void choosingAgainKeepsTheRateUntilTheNewSourceHasAPrice() {
        rates.choose(Map.of(XYZ_BTC, 1.0, BTC_USDT, 5e6, BTC_USDC, 4e6));
        rates.price(BTC_USDT, 50_000, NOW);
        rates.choose(Map.of(XYZ_BTC, 1.0, BTC_USDT, 4e6, BTC_USDC, 5e6));
        assertEquals(50_000, rates.rate("BTC", NOW));

        rates.price(BTC_USDT, 51_000, NOW + 1_000);
        assertEquals(50_000, rates.rate("BTC", NOW + 1_000));
        rates.price(BTC_USDC, 49_000, NOW + 1_000);
        assertEquals(49_000, rates.rate("BTC", NOW + 1_000));
    }

    @Test
    void aCurrencyWhoseSourceIsGoneLosesItsRate() {
        rates.choose(Map.of(XYZ_BTC, 1.0, BTC_USDT, 1.0));
        rates.price(BTC_USDT, 50_000, NOW);
        rates.choose(Map.of(XYZ_BTC, 1.0));

        assertEquals(Double.NaN, rates.rate("BTC", NOW));
    }

    private static Instrument pair(String base, String quote) {
        return new Instrument("binance", base + quote, base, quote);
    }
}

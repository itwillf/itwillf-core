package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TradeTest {

    @Test
    void rejectsAPriceOrQuantityThatIsNotAFinitePositiveNumber() {
        for (double bad : new double[] {
                Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -1.0}) {
            assertThrows(IllegalArgumentException.class, () -> trade(bad, 1.0), "price " + bad);
            assertThrows(IllegalArgumentException.class, () -> trade(1.0, bad), "quantity " + bad);
        }
    }

    private static Trade trade(double price, double quantity) {
        return new Trade("binance", "AUSDT", price, quantity, Side.BUY, 0L, 1L);
    }
}

package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Instrument;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CoverageTest {

    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Instrument ETH = new Instrument("binance", "ETHUSDT", "ETH", "USDT");

    private final Coverage coverage = new Coverage();

    @Test
    void waitsForAConnectionThatHasNotConnectedYet() {
        connection(0, false);
        connection(1, false);
        connection(0, true);
        second(0, BTC);
        assertFalse(coverage.isComplete());

        connection(1, true);
        assertFalse(coverage.isComplete());
        second(1, ETH);
        assertTrue(coverage.isComplete());
        assertEquals(Set.of(BTC, ETH), coverage.pairs());
    }

    @Test
    void isNoLongerCompleteOnceAnotherConnectionDeliversAPart() {
        connection(0, true);
        second(0, BTC);
        assertTrue(coverage.isComplete());

        second(1, ETH);
        assertFalse(coverage.isComplete(), "1 is not up");
        connection(1, true);
        second(1, ETH);
        assertTrue(coverage.isComplete());
    }

    private void connection(int number, boolean up) {
        coverage.connected(new ConnectionState("binance", number, up));
    }

    private void second(int connection, Instrument pair) {
        coverage.closed(new ClosedSecond("binance", connection, 1_000, Set.of(pair), Map.of(), Set.of()));
    }
}

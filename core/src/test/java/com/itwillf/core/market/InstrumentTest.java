package com.itwillf.core.market;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class InstrumentTest {

    @Test
    void acceptsNonAsciiSymbols() {
        assertDoesNotThrow(() -> new Instrument("binance", "币安人生USDT", "币安人生", "USDT"));
    }

    @Test
    void rejectsTextPostgresCannotStore() {
        for (String bad : new String[] {"A\0B", "\ud800", ""}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Instrument("binance", bad, "B", "USDT"), bad);
        }
    }
}

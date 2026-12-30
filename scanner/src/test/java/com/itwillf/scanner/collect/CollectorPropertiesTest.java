package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.scanner.ScannerApplication;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;

class CollectorPropertiesTest {

    @Test
    void binanceComesFirstInAnyOrder() {
        var properties = properties(new LinkedHashSet<>(List.of("bybit", "binance")));
        assertEquals(List.of("binance", "bybit"), List.copyOf(properties.exchanges()));
        assertEquals(Set.of("bybit"), properties(Set.of("bybit")).exchanges());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "binance,kraken", "Binance"})
    void anUnknownOrEmptyListFailsTheStartWithTheNamesThatExist(String exchanges) {
        // As the environment variable that application.yml names.
        var app = new SpringApplicationBuilder(ScannerApplication.class);
        Throwable failure = assertThrows(Exception.class, () -> app.run("--server.port=0", "--itwillf.database-url=",
                "--ITWILLF_EXCHANGES=" + exchanges).close());

        while (failure.getCause() != null) {
            failure = failure.getCause();
        }
        assertTrue(failure.getMessage().contains("must name one or more of binance,bybit, but it is \""
                + exchanges + "\""), failure.toString());
    }

    private static CollectorProperties properties(Set<String> exchanges) {
        return new CollectorProperties("postgresql://me:s3cret@db/x", exchanges, null, null, null);
    }

    @Test
    void doesNotNameTheDatabase() {
        assertTrue(!properties(Set.of("binance")).toString().contains("s3cret"));
    }
}

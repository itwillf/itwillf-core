package com.itwillf.scanner.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JoinsTest {

    private static final Instant JOINED = Instant.parse("2026-12-25T00:10:00Z");
    private static final CoinLink BTC = new CoinLink("BTC", "binance", "bybit", JOINED, 50_000.5, 49_900);

    private final Joins joins = new Joins("binance", "bybit", new CoinRules(Set.of("RULED"), Set.of("APART")));

    @TempDir
    private Path directory;

    @Test
    void tellsWhatWasJoinedAndWhatWasNot() {
        joins.given(List.of(new CoinLink("ETH", "binance", "bybit", JOINED.minusSeconds(86_400), 2_000, 2_001)));
        joins.compared(Map.of(new Listing("binance", "BTC"), quote(50_000),
                new Listing("bybit", "BTC"), quote(49_000),
                new Listing("binance", "ETH"), quote(2_000), new Listing("bybit", "ETH"), quote(2_000),
                new Listing("binance", "INIT"), quote(0.1), new Listing("bybit", "INIT"), quote(0.08),
                new Listing("binance", "SOL"), quote(100), new Listing("bybit", "ADA"), quote(1)));
        joins.joined(BTC);
        joins.compared(Map.of(new Listing("binance", "INIT"), quote(0.1), new Listing("bybit", "INIT"), quote(0.075),
                new Listing("binance", "RULED"), quote(1), new Listing("bybit", "RULED"), quote(9),
                new Listing("binance", "APART"), quote(1), new Listing("bybit", "APART"), quote(1),
                new Listing("binance", "THIN"), quote(1), new Listing("bybit", "THIN"), quote(Double.NaN)));

        assertEquals("""

                On binance and bybit: 6 tickers
                  joined by their prices: 1
                    2026-12-25 00:10  BTC             50000.5 and 49900.0
                  joined before the start: 1
                  joined by coins.yml: 1
                  not joined: 3
                    APART           bybit +0.0% to +0.0% away in 1 minutes, lately 1.00000 and 1.00000; kept apart by coins.yml
                    INIT            bybit -25.0% to -20.0% away in 2 minutes, lately 0.100000 and 0.0750000
                    THIN            never with a price on both
                """, joins.text());
    }

    @Test
    void aFileOfOneRunStartsAnother() throws Exception {
        CoinLink odd = new CoinLink("A,\"B", "binance", "bybit", JOINED, 1e-9, 1.01e-9);
        joins.joined(BTC);
        joins.joined(odd);
        joins.compared(Map.of(new Listing("binance", "INIT"), quote(0.1), new Listing("bybit", "INIT"), quote(0.08)));
        Path file = directory.resolve("joins.csv");

        joins.write(file);

        assertEquals("joined_at,binance_price,bybit_price,minutes,least_difference_pct,most_difference_pct,ticker",
                Files.readAllLines(file).getFirst());
        assertEquals(",0.1,0.08,1,-20.00,-20.00,INIT", Files.readAllLines(file).get(3));
        assertEquals(List.of(odd, BTC), Joins.read(file, "binance", "bybit"));
    }

    @Test
    void anotherFileIsRefused() throws Exception {
        Path file = directory.resolve("events.csv");
        Files.writeString(file, "detected_at,alerted_at\n");

        assertThrows(IllegalArgumentException.class, () -> Joins.read(file, "binance", "bybit"));
    }

    private static Quote quote(double price) {
        return new Quote(price, 0);
    }
}

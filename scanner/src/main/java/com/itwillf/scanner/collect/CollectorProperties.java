package com.itwillf.scanner.collect;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Without a database URL nothing is collected.
 *
 * @param exchanges     those to watch. Whatever order they are given in, Binance is the first: its stocks
 *                      serve the others, and it gives joined coins their keys
 * @param startPatience how long the first exchange that is prepared waits for the others
 */
@ConfigurationProperties("itwillf")
record CollectorProperties(String databaseUrl, Set<String> exchanges, Duration startPatience,
                           Address binance, Address bybit) {

    static final String BINANCE = "binance";
    static final String BYBIT = "bybit";
    private static final List<String> KNOWN = List.of(BINANCE, BYBIT);

    record Address(URI restUrl, URI streamUrl) {
    }

    CollectorProperties {
        Set<String> given = exchanges == null ? Set.of() : exchanges;
        if (given.isEmpty() || !KNOWN.containsAll(given)) {
            throw new IllegalArgumentException("itwillf.exchanges (ITWILLF_EXCHANGES) must name one or more of "
                    + String.join(",", KNOWN) + ", but it is \"" + String.join(",", given) + "\"");
        }
        exchanges = new LinkedHashSet<>(KNOWN);
        exchanges.retainAll(given);
    }

    /** Leaves the database URL out, because it holds the password. */
    @Override
    public String toString() {
        return "CollectorProperties[exchanges=" + exchanges + ", startPatience=" + startPatience
                + ", binance=" + binance + ", bybit=" + bybit + "]";
    }
}

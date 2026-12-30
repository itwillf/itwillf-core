package com.itwillf.core.coin;

import java.util.Set;

/**
 * What coins.yml decides about tickers on more than one exchange, whatever their prices say.
 *
 * @param joined   the same coin everywhere
 * @param separate a different coin on each exchange; this wins over {@code joined}
 */
public record CoinRules(Set<String> joined, Set<String> separate) {

    public CoinRules {
        joined = Set.copyOf(joined);
        separate = Set.copyOf(separate);
    }
}

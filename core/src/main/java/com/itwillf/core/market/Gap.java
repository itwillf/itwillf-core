package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

import java.util.Set;

/** Trades may be missing from fromMs up to toMs. */
public record Gap(String exchange, Set<String> symbols, long fromMs, long toMs) {

    /** The {@code toMs} of a gap that is still open: it ends when the pairs are covered again. */
    public static final long OPEN = Long.MAX_VALUE;

    public Gap {
        requireNonNull(exchange, "exchange");
        symbols = Set.copyOf(requireNonNull(symbols, "symbols"));
    }
}

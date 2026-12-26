package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

import java.util.Map;
import java.util.Set;

/**
 * One second of one connection. A pair in neither map nor set had no trades, and that is certain.
 * A pair in {@code unknown} is never in {@code traded}, even if some of its trades arrived.
 */
public record ClosedSecond(String exchange, int connection, long startMs,
                           Set<Instrument> pairs, Map<Instrument, Bar> traded,
                           Set<Instrument> unknown) {

    public ClosedSecond {
        requireNonNull(exchange, "exchange");
        pairs = Set.copyOf(requireNonNull(pairs, "pairs"));
        traded = Map.copyOf(requireNonNull(traded, "traded"));
        unknown = Set.copyOf(requireNonNull(unknown, "unknown"));
    }
}

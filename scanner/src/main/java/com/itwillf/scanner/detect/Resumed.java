package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.TrackedEvent;
import java.util.List;

/** What a scanner that takes over goes on with: events, and the tickers known to be the same coin. */
public record Resumed(List<TrackedEvent> events, List<CoinLink> links) {

    static final Resumed NOTHING = new Resumed(List.of(), List.of());

    public Resumed {
        events = List.copyOf(requireNonNull(events, "events"));
        links = List.copyOf(requireNonNull(links, "links"));
    }
}

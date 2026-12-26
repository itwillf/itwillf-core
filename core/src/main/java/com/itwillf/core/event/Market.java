package com.itwillf.core.event;

/** How the wider market moved over the event, in plain percent. Any field may be null. */
public record Market(Double medianChangePct, Double btcChangePct, Double ethChangePct) {

    public Market {
        Numbers.requireFiniteIfPresent(medianChangePct, "medianChangePct");
        Numbers.requireFiniteIfPresent(btcChangePct, "btcChangePct");
        Numbers.requireFiniteIfPresent(ethChangePct, "ethChangePct");
    }
}

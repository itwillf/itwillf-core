package com.itwillf.core.event;

import static java.util.Objects.requireNonNull;

/**
 * What one exchange shows for an event. {@code priceChangePct} is plain percent: 18.0 means +18%.
 * {@code volumeMultiple} may be null.
 */
public record Venue(String exchange, String pair, double priceChangePct,
                    Double volumeMultiple, String url) {

    public Venue {
        requireNonNull(exchange, "exchange");
        requireNonNull(pair, "pair");
        requireNonNull(url, "url");
        Numbers.requireFinite(priceChangePct, "priceChangePct");
        Numbers.requireFiniteIfPresent(volumeMultiple, "volumeMultiple");
    }
}

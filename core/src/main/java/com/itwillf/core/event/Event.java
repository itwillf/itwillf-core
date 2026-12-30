package com.itwillf.core.event;

import static java.util.Objects.requireNonNull;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One coin's unusual activity (intent/spec.md, 7.5). Percentages are plain percent: 18.0 means
 * +18%. Only {@code alertedAt}, {@code endedAt}, {@code endReason}, {@code volumeMultiple},
 * {@code buySharePct}, {@code market}, {@code listedAt} and the two prices may be null.
 *
 * @param startPrice of the leading pair in dollars, from which the price changes are measured. Null
 *                   in events stored before 2026-12-30
 * @param price      the same at {@code updatedAt}, or when it was last known
 */
public record Event(
        UUID id, long revision, String coin, Level level, Phase phase, Direction direction,
        String headline, Instant startedAt, Instant detectedAt, Instant alertedAt,
        Instant updatedAt, Instant endedAt, EndReason endReason,
        Double startPrice, Double price,
        double priceChangePct, double peakPriceChangePct, Double volumeMultiple,
        int windowSeconds, Double buySharePct, double strength,
        List<Venue> venues, Market market, String chartUrl, Instant listedAt,
        boolean dataInterrupted) {

    public Event {
        requireNonNull(id, "id");
        requireNonNull(coin, "coin");
        requireNonNull(level, "level");
        requireNonNull(phase, "phase");
        requireNonNull(direction, "direction");
        requireNonNull(headline, "headline");
        requireNonNull(startedAt, "startedAt");
        requireNonNull(detectedAt, "detectedAt");
        requireNonNull(updatedAt, "updatedAt");
        requireNonNull(chartUrl, "chartUrl");
        Numbers.requireFiniteIfPresent(startPrice, "startPrice");
        Numbers.requireFiniteIfPresent(price, "price");
        Numbers.requireFinite(priceChangePct, "priceChangePct");
        Numbers.requireFinite(peakPriceChangePct, "peakPriceChangePct");
        Numbers.requireFiniteIfPresent(volumeMultiple, "volumeMultiple");
        Numbers.requireFiniteIfPresent(buySharePct, "buySharePct");
        Numbers.requireFinite(strength, "strength");
        venues = List.copyOf(requireNonNull(venues, "venues"));
    }

    public Event withRevision(long revision) {
        return new Event(
                id, revision, coin, level, phase, direction, headline, startedAt, detectedAt,
                alertedAt, updatedAt, endedAt, endReason, startPrice, price, priceChangePct, peakPriceChangePct,
                volumeMultiple, windowSeconds, buySharePct, strength, venues, market, chartUrl,
                listedAt, dataInterrupted);
    }
}

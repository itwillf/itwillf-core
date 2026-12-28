package com.itwillf.core.event;

import static java.util.Objects.requireNonNull;

import java.util.Map;

/**
 * What is needed to go on with an event after a restart, beyond what the page shows. As of the
 * event's {@code updatedAt}. Prices and volumes are in dollars.
 *
 * @param leadSymbol         the pair that gives the event its price
 * @param startPrices        of the coin's pairs at the start of the event, by symbol
 * @param peakPrice          the lead's furthest price in the event's direction
 * @param peakVolume         the most that the lead traded in the event's window; only kept up to
 *                           date for an event with volume only
 * @param lastExtremeMs      when the peak was reached
 * @param lastDetectionMs    later than the last detection by the time without data since then;
 *                           after a restart, quiet time counts from the restart instead
 * @param interruptedSinceMs {@link #NOT_INTERRUPTED} if the lead's price is known
 * @param marketAtStart      prices of the then liquid coins that make up the market, and of BTC and
 *                           ETH, by coin
 * @param buyVolume          what takers bought since the start
 * @param totalVolume        what was traded since the start
 * @param phase              the phase of an event that is over as if it were not; otherwise the
 *                           event's own
 * @param pastStartMs        since when the price is on the other side of the start; {@link
 *                           #NOT_PAST_START} if it is not
 * @param highest            null once the event goes by price
 * @param lowest             null once the event goes by price
 */
public record EventMemory(String leadSymbol, Map<String, Double> startPrices, double peakPrice,
                          double peakVolume, long lastExtremeMs, long lastDetectionMs,
                          long interruptedSinceMs, Map<String, Double> marketAtStart,
                          double buyVolume, double totalVolume, Phase phase, long pastStartMs,
                          Extreme highest, Extreme lowest) {

    public static final long NOT_INTERRUPTED = -1;
    public static final long NOT_PAST_START = -1;

    public EventMemory {
        requireNonNull(leadSymbol, "leadSymbol");
        requireNonNull(phase, "phase");
        startPrices = Map.copyOf(requireNonNull(startPrices, "startPrices"));
        marketAtStart = Map.copyOf(requireNonNull(marketAtStart, "marketAtStart"));
        Numbers.requireFinite(peakPrice, "peakPrice");
        Numbers.requireFinite(peakVolume, "peakVolume");
        Numbers.requireFinite(buyVolume, "buyVolume");
        Numbers.requireFinite(totalVolume, "totalVolume");
    }
}

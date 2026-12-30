package com.itwillf.core.event;

import static java.util.Objects.requireNonNull;

import java.util.HashMap;
import java.util.Map;

/**
 * What is needed to go on with an event after a restart, beyond what the page shows. As of the
 * event's {@code updatedAt}. Prices and volumes are in dollars, prices for one unit of the coin after
 * renames. Pairs and coins of Binance have their plain names, and others the exchange in front, as in
 * "bybit:XYZUSDT".
 *
 * @param leadSymbol         the pair that gives the event its price
 * @param startPrices        of the coin's pairs at the start of the event, by pair
 * @param peakPrice          the lead's furthest price in the event's direction
 * @param peakVolume         the most that the lead traded in the event's window; only kept up to
 *                           date for an event with volume only
 * @param lastExtremeMs      when the peak was reached
 * @param lastDetectionMs    later than the last detection by the time without data since then;
 *                           after a restart, quiet time counts from the restart instead
 * @param interruptedSinceMs {@link #NOT_INTERRUPTED} if the lead's price is known
 * @param marketAtStart      prices of the then liquid coins that make up the market, and of BTC and
 *                           ETH, by coin; these two without an exchange
 * @param buyVolume          what takers bought since the start
 * @param totalVolume        what was traded since the start
 * @param pastStartMs        since when the price is on the other side of the start; {@link
 *                           #NOT_PAST_START} if it is not
 * @param highest            null once the event goes by price
 * @param lowest             null once the event goes by price
 * @param afterOpposite      whether it took over the start of a move the other way
 * @param exchange           where the coin was first detected. Null in what was stored before there was
 *                           a second one: that is Binance
 * @param ticker             of the coin there, after renames. Null in the same: the event's coin is its
 *                           base
 */
public record EventMemory(String leadSymbol, Map<String, Double> startPrices, double peakPrice,
                          double peakVolume, long lastExtremeMs, long lastDetectionMs,
                          long interruptedSinceMs, Map<String, Double> marketAtStart,
                          double buyVolume, double totalVolume, long pastStartMs,
                          Extreme highest, Extreme lowest, boolean afterOpposite,
                          String exchange, String ticker) {

    public static final long NOT_INTERRUPTED = -1;
    public static final long NOT_PAST_START = -1;

    public EventMemory {
        requireNonNull(leadSymbol, "leadSymbol");
        startPrices = Map.copyOf(requireNonNull(startPrices, "startPrices"));
        marketAtStart = Map.copyOf(requireNonNull(marketAtStart, "marketAtStart"));
        Numbers.requireFinite(peakPrice, "peakPrice");
        Numbers.requireFinite(peakVolume, "peakVolume");
        Numbers.requireFinite(buyVolume, "buyVolume");
        Numbers.requireFinite(totalVolume, "totalVolume");
    }

    /** With prices for one of the coin, if they were for this many. */
    EventMemory perUnit(double units) {
        if (units == 1) {
            return this;
        }
        Map<String, Double> each = new HashMap<>();
        startPrices.forEach((pair, price) -> each.put(pair, price / units));
        return new EventMemory(leadSymbol, each, peakPrice / units, peakVolume, lastExtremeMs,
                lastDetectionMs, interruptedSinceMs, marketAtStart, buyVolume, totalVolume,
                pastStartMs, highest == null ? null : highest.times(1 / units),
                lowest == null ? null : lowest.times(1 / units), afterOpposite, exchange, ticker);
    }
}

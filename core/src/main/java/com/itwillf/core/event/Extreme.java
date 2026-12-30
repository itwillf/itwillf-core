package com.itwillf.core.event;

/**
 * The furthest that a price has been from the start of an event, to one side.
 *
 * @param price        the start price if it has not been on that side
 * @param atMs         when it was there first
 * @param isMostlyLost whether so much was given back since that a move that way is fading
 */
public record Extreme(double price, long atMs, boolean isMostlyLost) {

    public Extreme {
        Numbers.requireFinite(price, "price");
    }

    Extreme times(double factor) {
        return new Extreme(price * factor, atMs, isMostlyLost);
    }
}

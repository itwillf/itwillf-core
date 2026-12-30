package com.itwillf.core.detect;

import com.itwillf.core.market.Instrument;

/**
 * A pair that moved unusually in one window, and still did when it was looked at again. A pair that
 * is where its quote currency's rate comes from, such as USDT/TRY, has its price in that currency
 * instead of dollars.
 *
 * @param coin        the base, or the whole pair if its quote currency takes its rate from it
 * @param startMs     start of the window that first met the conditions
 * @param atMs        end of the second that this is about
 * @param startPrice  dollars, at that start
 * @param change      in dollars, as a fraction, in the window that ends now
 * @param price       whether the price moved unusually
 * @param volume      whether the volume was unusual
 * @param priceScore  0 while a move is not confirmed
 * @param strength    after the window's factor
 * @param multiple    volume ÷ usual; NaN in a pair's first hour, or if there is no usual volume
 * @param buyShare    the share of the volume that takers bought
 * @param dollarPair  whether it is traded against dollars
 * @param listedAtMs  -1 if the pair was not listed within the past 24 hours
 */
public record Detection(Instrument pair, String coin, int windowSeconds, long startMs, long atMs,
                        double startPrice, double change, boolean price, boolean volume,
                        double priceScore, double volumeScore, double strength, double multiple,
                        double buyShare, boolean dollarPair, long listedAtMs) {

    /** Before the window's factor. */
    static double combined(double priceScore, double volumeScore) {
        return Math.max(priceScore, volumeScore) + Math.min(priceScore, volumeScore) / 2;
    }

    /** The same move, with another start price and strength. */
    public Detection with(double newStartPrice, double newStrength) {
        return new Detection(pair, coin, windowSeconds, startMs, atMs, newStartPrice, change, price,
                volume, priceScore, volumeScore, newStrength, multiple, buyShare, dollarPair,
                listedAtMs);
    }

    /** As if only this share of the change had happened, with the same volume. */
    public Detection withShareOfChange(double share) {
        double before = combined(priceScore, volumeScore);
        if (!(before > 0)) {
            return this;
        }
        double newScore = share * priceScore;
        return new Detection(pair, coin, windowSeconds, startMs, atMs, startPrice, share * change,
                price, volume, newScore, volumeScore,
                strength * combined(newScore, volumeScore) / before, multiple, buyShare,
                dollarPair, listedAtMs);
    }
}

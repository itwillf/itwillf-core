package com.itwillf.core.detect;

import com.itwillf.core.market.Instrument;
import java.util.Map;
import java.util.Set;

/**
 * What pairs cost and traded just now, in dollars. NaN if unknown or without a
 * rate. Only a price of a pair such as USDT/TRY, where a currency's rate comes from, is in that
 * currency.
 *
 * <p>Each pair is known up to the last second that its own connection closed, which may be a little
 * earlier than that of another pair. Times are multiples of a second.
 */
public interface Prices {

    /** At the end of its last closed second. After a gap, NaN until it trades again. */
    double price(Instrument pair);

    /** Up to 6 min back. */
    double priceAt(Instrument pair, long ms);

    /** What takers bought, up to 6 min back. */
    double buyVolume(Instrument pair, long fromMs, long toMs);

    /** Up to 6 min back. */
    double volume(Instrument pair, long fromMs, long toMs);

    /** What it traded in the past 24 hours, or since its listing if that is less. */
    double dayVolume(Instrument pair);

    /**
     * Whether the pair is watched and has its history, so that it is looked at every second. Its
     * price may be known without that.
     */
    boolean isEvaluated(Instrument pair);

    /** Whether a move of it would be found now: it is evaluated, and its shortest window is usable. */
    boolean canDetect(Instrument pair);

    /** The pairs watched now. */
    Set<Instrument> pairsOf(String coin);

    /**
     * Whether every pair of the coin was listed within the past 24 hours. True for a coin without
     * pairs, but false before any pair of an exchange is known: it may have old ones.
     */
    boolean isNew(String coin);

    /** The largest dollar pair of each liquid coin, by coin; stocks and trackers included. */
    Map<String, Instrument> liquid();

    /** Those of them that make up the crypto median. */
    Set<String> cryptoMarket();
}

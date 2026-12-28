package com.itwillf.core.detect;

import com.itwillf.core.market.Instrument;
import java.util.Map;
import java.util.Set;

/**
 * What the pairs of one exchange cost and traded just now, in dollars. NaN if unknown or without a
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

    /** The pairs watched now. */
    Set<Instrument> pairsOf(String coin);

    /** The largest dollar pair of each liquid coin, by coin; stocks and trackers included. */
    Map<String, Instrument> liquid();

    /** Those of them that make up the crypto median. */
    Set<String> cryptoMarket();
}

package com.itwillf.core.event;

import com.itwillf.core.coin.Listing;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * The changing numbers of an event as the page shows them (ui/src/live/format.ts). Null where it
 * shows none.
 *
 * @param median 0 for a flat market
 */
record PageNumbers(Double change, Double multiple, Double median, Double btc, List<String> pairs) {

    /** The page calls a market that moved by less than this flat. */
    private static final double FLAT_PCT = 0.5;

    static PageNumbers of(Event event) {
        Market market = event.market();
        Double median = market == null ? null : market.medianChangePct();
        return new PageNumbers(
                event.direction() == Direction.NONE ? null : rounded(event.priceChangePct()),
                rounded(event.volumeMultiple()),
                median != null && Math.abs(median) < FLAT_PCT ? Double.valueOf(0) : rounded(median),
                market == null ? null : rounded(market.btcChangePct()),
                event.venues().stream()
                        .map(venue -> Listing.key(venue.exchange(), venue.pair())).toList());
    }

    /** One decimal below 10, none from there on. */
    private static Double rounded(Double value) {
        if (value == null) {
            return null;
        }
        return Math.abs(value) < 10
                ? new BigDecimal(value).setScale(1, RoundingMode.HALF_UP).doubleValue()
                : (double) Math.round(value);
    }
}

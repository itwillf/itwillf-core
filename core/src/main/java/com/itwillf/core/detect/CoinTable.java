package com.itwillf.core.detect;

import java.util.Map;
import java.util.Set;

/**
 * What coins.yml says about the coins of one exchange, by their base ticker. A coin it does not
 * name is an ordinary one.
 *
 * @param dollars    dollars and dollar stablecoins; worth 1 USD as a quote currency
 * @param standalone other currencies and gold, which do not follow the crypto market
 * @param stocks     tokenized stocks and funds
 * @param trackers   tokens that follow one coin or stock
 * @param renames    bases that are another name, or many units, of a coin
 */
public record CoinTable(Set<String> dollars, Set<String> standalone, Set<String> stocks,
                        Map<String, Tracker> trackers, Map<String, Rename> renames) {

    /** The coins that lead the crypto market, so that comparing them with it says little. */
    private static final Set<String> LEADERS = Set.of("BTC", "ETH");

    public CoinTable {
        dollars = Set.copyOf(dollars);
        standalone = Set.copyOf(standalone);
        stocks = Set.copyOf(stocks);
        trackers = Map.copyOf(trackers);
        renames = Map.copyOf(renames);
    }

    /** @param leverage how far the token moves when its coin moves by 1; negative if opposite */
    public record Tracker(String coin, double leverage) {
    }

    /** @param units how many of the coin one of the base is */
    public record Rename(String coin, double units) {
    }

    /** What the moves of a coin are compared with. */
    public sealed interface Reference {

        /** The median of the liquid coins. */
        record CryptoMarket() implements Reference {
        }

        /** The median of the liquid stocks. */
        record Stocks() implements Reference {
        }

        /** The change of this coin times the leverage. */
        record Coin(String coin, double leverage) implements Reference {
        }

        /** Its moves count in full. */
        record Nothing() implements Reference {
        }
    }

    /** CAT for 1000CAT; otherwise the base itself. */
    public String ticker(String base) {
        Rename rename = renames.get(base);
        return rename == null ? base : rename.coin();
    }

    /** 1000 for 1000CAT; otherwise 1. */
    public double units(String base) {
        Rename rename = renames.get(base);
        return rename == null ? 1 : rename.units();
    }

    boolean isLeader(String base) {
        return LEADERS.contains(base);
    }

    public Reference referenceOf(String base) {
        if (LEADERS.contains(base) || dollars.contains(base) || standalone.contains(base)) {
            return new Reference.Nothing();
        }
        Tracker tracker = trackers.get(base);
        if (tracker != null) {
            return new Reference.Coin(tracker.coin(), tracker.leverage());
        }
        return stocks.contains(base) ? new Reference.Stocks() : new Reference.CryptoMarket();
    }
}

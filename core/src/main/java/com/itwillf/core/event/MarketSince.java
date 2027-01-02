package com.itwillf.core.event;

import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Median;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** How the coins that were liquid at the start of an event have changed since. */
final class MarketSince {

    static final String BTC = "BTC";
    static final String ETH = "ETH";

    /** In order: BTC and ETH are those of the first one that has them. */
    private final List<String> exchanges;
    private final Map<String, Double> atStart;
    /** The pairs that those prices are of. After a restart, the coins' largest dollar pairs. */
    private final Instrument[] pairs;
    private final String[] coins;
    private final double[] startPrices;
    /** Null as long as nothing is known. */
    private Market changes;

    /** Goes on after a restart. */
    MarketSince(Map<String, Double> atStart, Market changes, List<String> exchanges) {
        this.exchanges = exchanges;
        this.atStart = Map.copyOf(atStart);
        this.changes = changes;
        coins = this.atStart.keySet().toArray(String[]::new);
        startPrices = Arrays.stream(coins).mapToDouble(this.atStart::get).toArray();
        pairs = new Instrument[coins.length];
    }

    static MarketSince start(long startMs, List<String> exchanges, Prices prices) {
        Map<String, Instrument> liquid = prices.liquid();
        Map<String, Instrument> pairs = new HashMap<>();
        Set<String> coins = new HashSet<>(prices.cryptoMarket());
        coins.add(BTC);
        coins.add(ETH);
        Map<String, Double> atStart = new HashMap<>();
        for (String coin : coins) {
            Instrument pair = pairOf(coin, exchanges, liquid);
            double price = pair == null ? Double.NaN : prices.priceAt(pair, startMs);
            if (price > 0) {
                atStart.put(coin, price);
                pairs.put(coin, pair);
            }
        }
        MarketSince market = new MarketSince(atStart, null, exchanges);
        Arrays.setAll(market.pairs, i -> pairs.get(market.coins[i]));
        return market;
    }

    private static Instrument pairOf(String coin, List<String> exchanges,
                                     Map<String, Instrument> liquid) {
        if (!coin.equals(BTC) && !coin.equals(ETH)) {
            return liquid.get(coin);
        }
        return exchanges.stream().map(exchange -> liquid.get(Listing.key(exchange, coin)))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    Map<String, Double> atStart() {
        return atStart;
    }

    /** A number that is not known now stays as it was. */
    Market changes(Prices prices) {
        Map<String, Instrument> liquid = prices.liquid();
        double[] ofCoins = new double[coins.length];
        int known = 0;
        Double btc = changes == null ? null : changes.btcChangePct();
        Double eth = changes == null ? null : changes.ethChangePct();
        for (int i = 0; i < coins.length; i++) {
            if (pairs[i] == null) {
                pairs[i] = pairOf(coins[i], exchanges, liquid);
            }
            double change = pairs[i] == null
                    ? Double.NaN : 100 * (prices.price(pairs[i]) / startPrices[i] - 1);
            if (Double.isNaN(change)) {
                continue;
            }
            switch (coins[i]) {
                case BTC -> btc = change;
                case ETH -> eth = change;
                default -> ofCoins[known++] = change;
            }
        }
        Double median = known > 0 ? Double.valueOf(Median.of(ofCoins, known))
                : changes == null ? null : changes.medianChangePct();
        if (median != null || btc != null || eth != null) {
            changes = new Market(median, btc, eth);
        }
        return changes;
    }
}

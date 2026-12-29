package com.itwillf.core.event;

import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Median;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** How the coins that were liquid at the start of an event have changed since. */
final class MarketSince {

    static final String BTC = "BTC";
    static final String ETH = "ETH";

    private final Map<String, Double> atStart;
    /** The pairs that those prices are of. After a restart, the coins' largest dollar pairs. */
    private final Instrument[] pairs;
    private final String[] coins;
    private final double[] startPrices;
    /** Null as long as nothing is known. */
    private Market changes;

    /** Goes on after a restart. */
    MarketSince(Map<String, Double> atStart, Market changes) {
        this.atStart = Map.copyOf(atStart);
        this.changes = changes;
        coins = this.atStart.keySet().toArray(String[]::new);
        startPrices = Arrays.stream(coins).mapToDouble(this.atStart::get).toArray();
        pairs = new Instrument[coins.length];
    }

    static MarketSince start(long startMs, Prices prices) {
        Map<String, Instrument> liquid = prices.liquid();
        Set<String> coins = new HashSet<>(prices.cryptoMarket());
        coins.add(BTC);
        coins.add(ETH);
        Map<String, Double> atStart = new HashMap<>();
        for (String coin : coins) {
            Instrument pair = liquid.get(coin);
            double price = pair == null ? Double.NaN : prices.priceAt(pair, startMs);
            if (price > 0) {
                atStart.put(coin, price);
            }
        }
        MarketSince market = new MarketSince(atStart, null);
        Arrays.setAll(market.pairs, i -> liquid.get(market.coins[i]));
        return market;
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
                pairs[i] = liquid.get(coins[i]);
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

package com.itwillf.core.event;

import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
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
    private final Map<String, Instrument> pairs = new HashMap<>();
    /** Null as long as nothing is known. */
    private Market changes;

    /** Goes on after a restart. */
    MarketSince(Map<String, Double> atStart, Market changes) {
        this.atStart = Map.copyOf(atStart);
        this.changes = changes;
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
        atStart.keySet().forEach(coin -> market.pairs.put(coin, liquid.get(coin)));
        return market;
    }

    Map<String, Double> atStart() {
        return atStart;
    }

    /** A number that is not known now stays as it was. */
    Market changes(Prices prices) {
        Map<String, Instrument> liquid = prices.liquid();
        double[] ofCoins = new double[atStart.size()];
        int known = 0;
        Double btc = changes == null ? null : changes.btcChangePct();
        Double eth = changes == null ? null : changes.ethChangePct();
        for (Map.Entry<String, Double> start : atStart.entrySet()) {
            String coin = start.getKey();
            Instrument pair = pairs.computeIfAbsent(coin, liquid::get);
            double change = pair == null
                    ? Double.NaN : 100 * (prices.price(pair) / start.getValue() - 1);
            if (Double.isNaN(change)) {
                continue;
            }
            switch (coin) {
                case BTC -> btc = change;
                case ETH -> eth = change;
                default -> ofCoins[known++] = change;
            }
        }
        Double median = known > 0 ? Double.valueOf(median(ofCoins, known))
                : changes == null ? null : changes.medianChangePct();
        if (median != null || btc != null || eth != null) {
            changes = new Market(median, btc, eth);
        }
        return changes;
    }

    private static double median(double[] values, int count) {
        Arrays.sort(values, 0, count);
        return (values[(count - 1) / 2] + values[count / 2]) / 2;
    }
}

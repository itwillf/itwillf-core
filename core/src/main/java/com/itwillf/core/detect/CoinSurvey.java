package com.itwillf.core.detect;

import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Median;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

/** What changes slowly and is looked at once a minute: which coins are liquid, and what is typical. */
final class CoinSurvey {

    private final DetectionSettings settings;
    /** The detector's own, which changes. */
    private final Map<Instrument, WatchedPair> pairs;
    private final UsdRates rates;
    private final Market market;
    private final DollarPrices prices;
    private final Normal[] typical;

    CoinSurvey(DetectionSettings settings, Map<Instrument, WatchedPair> pairs, UsdRates rates,
               Market market, DollarPrices prices) {
        this.settings = settings;
        this.pairs = pairs;
        this.rates = rates;
        this.market = market;
        this.prices = prices;
        typical = new Normal[settings.windows().size()];
    }

    /** What is normal for a liquid coin, by window. Null as long as nothing is known of any. */
    Normal[] typical() {
        return typical;
    }

    void run(long nowMs) {
        pairs.values().removeIf(pair -> pair.isForgotten(nowMs));
        findTypical(findCoins(), nowMs);
    }

    /** Which pairs give the rates, which are liquid, and which make up the market. */
    private Collection<WatchedPair> findCoins() {
        Map<Instrument, Double> volumes = new HashMap<>();
        for (WatchedPair pair : pairs.values()) {
            if (pair.connection != WatchedPair.NOWHERE) {
                volumes.put(pair.pair, pair.dayVolume());
            }
        }
        rates.choose(volumes);

        Map<String, Set<Instrument>> byCoin = new HashMap<>();
        Map<String, WatchedPair> liquid = new HashMap<>();
        for (Instrument instrument : volumes.keySet()) {
            WatchedPair pair = pairs.get(instrument);
            Instrument source = rates.source(instrument.quote());
            pair.rateSource = source == null ? null : pairs.get(source);
            pair.coin = rates.isInverseSource(instrument)
                    ? instrument.base() + "/" + instrument.quote() : instrument.base();
            byCoin.computeIfAbsent(pair.coin, coin -> new HashSet<>()).add(instrument);
            if (pair.dollarPair && pair.dayVolume() >= settings.minDayVolumeUsd()) {
                liquid.merge(pair.coin, pair, CoinSurvey::larger);
            }
        }
        List<WatchedPair> crypto = new ArrayList<>();
        List<WatchedPair> stocks = new ArrayList<>();
        for (WatchedPair pair : liquid.values()) {
            if (pair.reference instanceof Reference.CryptoMarket) {
                crypto.add(pair);
            } else if (pair.reference instanceof Reference.Stocks) {
                stocks.add(pair);
            }
        }
        market.coins(crypto, stocks);
        prices.coins(byCoin, liquid, crypto);
        return liquid.values();
    }

    /** Equal volumes are told apart by symbol, so that the choice does not change by chance. */
    private static WatchedPair larger(WatchedPair one, WatchedPair other) {
        int order = Double.compare(one.dayVolume(), other.dayVolume());
        if (order == 0) {
            order = other.pair.symbol().compareTo(one.pair.symbol());
        }
        return order > 0 ? one : other;
    }

    /** The median of each number over the liquid coins that have a day of their own. */
    private void findTypical(Collection<WatchedPair> liquid, long nowMs) {
        List<WatchedPair> needy = pairs.values().stream()
                .filter(pair -> pair.needsTypical(nowMs)).toList();
        if (needy.isEmpty()) {
            return;
        }
        for (int i = 0; i < typical.length; i++) {
            List<Normal> normals = new ArrayList<>(liquid.size());
            for (WatchedPair pair : liquid) {
                Normal normal = pair.ownNormal(i, nowMs);
                if (normal != null) {
                    normals.add(normal);
                }
            }
            typical[i] = normals.isEmpty() ? null : new Normal(
                    median(normals, Normal::priceSpread),
                    Double.NaN,
                    median(normals, Normal::typicalLog),
                    median(normals, Normal::volumeSpread));
        }
        needy.forEach(pair -> pair.blend(nowMs));
    }

    private static double median(List<Normal> normals, ToDoubleFunction<Normal> number) {
        return Median.of(normals.stream().mapToDouble(number).toArray(), normals.size());
    }
}

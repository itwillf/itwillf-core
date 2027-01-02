package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.event.AllPrices.Source;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AllPricesTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final Instrument THOUSAND =
            new Instrument("binance", "1000CATUSDT", "1000CAT", "USDT");
    private static final Instrument CAT = new Instrument("bybit", "CATUSDT", "CAT", "USDT");
    private static final Instrument CAT_BTC = new Instrument("bybit", "CATBTC", "CAT", "BTC");
    private static final Instrument SOURCE =
            new Instrument("binance", "USDTTRY", "USDT", "TRY");

    private final FakePrices binance = new FakePrices();
    private final FakePrices bybit = new FakePrices();
    private final CoinIdentity identity = new CoinIdentity(List.of("binance", "bybit"),
            new CoinRules(Set.of(), Set.of()));
    private final AllPrices prices = new AllPrices(Map.of(
            "binance", new Source(binance, table(Map.of("1000CAT", new Rename("CAT", 1_000))), true),
            "bybit", new Source(bybit, table(Map.of()), true)), identity);

    private static CoinTable table(Map<String, Rename> renames) {
        return new CoinTable(Set.of("USDT"), Set.of(), Set.of(), Map.of(), renames);
    }

    @BeforeEach
    void watchPairs() {
        binance.now(NOW);
        bybit.now(NOW);
        binance.watch("1000CAT", THOUSAND, 5);
        binance.watch("USDT/TRY", SOURCE, 35);
        bybit.watch("CAT", CAT, 0.0051);
        bybit.watch("CAT", CAT_BTC, 0.0052);
        binance.liquid.put("1000CAT", THOUSAND);
        bybit.liquid.put("CAT", CAT);
        binance.crypto.add("1000CAT");
        bybit.crypto.add("CAT");
    }

    private void join() {
        identity.load(List.of(new CoinLink("CAT", "binance", "bybit", Instant.EPOCH, 1, 1)));
    }

    @Test
    void pricesAreForOneOfTheCoinAndVolumesInDollars() {
        assertEquals(0.005, prices.price(THOUSAND), 1e-12);
        assertEquals(0.005, prices.priceAt(THOUSAND, NOW), 1e-12);
        assertEquals(0.0051, prices.price(CAT), 1e-12);
        assertEquals(2_000, prices.volume(THOUSAND, NOW - 2_000, NOW), 1e-9);
        assertEquals(1_200, prices.buyVolume(THOUSAND, NOW - 2_000, NOW), 1e-9);
        assertEquals(1_000_000, prices.dayVolume(THOUSAND));
    }

    @Test
    void coinsAreNamedByTheirKeyAndChangeWithTheIdentity() {
        assertEquals(Set.of(THOUSAND), prices.pairsOf("CAT"));
        assertEquals(Set.of(CAT, CAT_BTC), prices.pairsOf("bybit:CAT"));
        assertEquals(Set.of(), prices.pairsOf("1000CAT"));
        assertEquals(Set.of(SOURCE), prices.pairsOf("USDT/TRY"));
        assertEquals(Map.of("CAT", THOUSAND, "bybit:CAT", CAT), prices.liquid());
        assertEquals(Set.of("CAT", "bybit:CAT"), prices.cryptoMarket());

        join();

        assertEquals(Set.of(THOUSAND, CAT, CAT_BTC), prices.pairsOf("CAT"));
        assertEquals(Set.of(), prices.pairsOf("bybit:CAT"));
        assertEquals(Set.of("CAT"), prices.liquid().keySet());
        assertNull(prices.liquid().get("bybit:CAT"));
        assertEquals(Set.of("CAT"), prices.cryptoMarket());
    }

    @Test
    void theLargestPairWhosePriceIsKnownIsTheLiquidOne() {
        join();
        bybit.dayVolumes.put(CAT, 2_000_000.0);
        assertSame(CAT, prices.liquid().get("CAT"));

        bybit.unknown(CAT, NOW - 1_000, NOW);
        assertSame(THOUSAND, prices.liquid().get("CAT"));

        binance.unknown(THOUSAND, NOW - 1_000, NOW);
        assertSame(CAT, prices.liquid().get("CAT"));
        assertTrue(prices.liquid().containsKey("CAT"));
    }

    @Test
    void anExchangeThatIsNotInUseOnlyShowsItsPrices() {
        join();
        assertTrue(prices.isEvaluated(CAT) && prices.canDetect(CAT));
        AllPrices some = new AllPrices(Map.of(
                "binance", new Source(binance, table(Map.of("1000CAT", new Rename("CAT", 1_000))), true),
                "bybit", new Source(bybit, table(Map.of()), false)), identity);
        bybit.dayVolumes.put(CAT, 2_000_000.0);

        assertEquals(0.0051, some.price(CAT), 1e-12);
        assertEquals(0.0051, some.priceAt(CAT, NOW), 1e-12);
        assertEquals(1_000, some.volume(CAT, NOW - 1_000, NOW), 1e-9);
        assertEquals(Set.of(THOUSAND, CAT, CAT_BTC), some.pairsOf("CAT"));
        assertSame(THOUSAND, some.liquid().get("CAT"));
        assertFalse(some.isEvaluated(CAT) || some.canDetect(CAT));
        assertTrue(some.isEvaluated(THOUSAND) && some.canDetect(THOUSAND));
    }

    @Test
    void aCoinIsNewOnlyIfItIsNewEverywhere() {
        bybit.listed.add("CAT");
        assertTrue(prices.isNew("bybit:CAT"));
        assertFalse(prices.isNew("CAT"));

        join();
        assertFalse(prices.isNew("CAT"));

        binance.listed.add("1000CAT");
        assertTrue(prices.isNew("CAT"));
    }

    @Test
    void aCoinIsNotNewWhileAnExchangeHasNoPairsYet() {
        bybit.listed.add("CAT");
        join();
        binance.unwatch(THOUSAND);
        assertTrue(prices.isNew("CAT"));

        binance.unwatch(SOURCE);
        assertFalse(prices.isNew("CAT"));
    }
}

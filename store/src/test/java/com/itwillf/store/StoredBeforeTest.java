package com.itwillf.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.event.AllPrices;
import com.itwillf.core.event.AllPrices.Source;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventBook;
import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.market.Instrument;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Events as the version before the second exchange wrote them: up from 100 to 110 in 10 s. */
class StoredBeforeTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final String EVENT = """
            {"id":"00000000-0000-0000-0000-000000000001","revision":7,"coin":"XYZ","level":"move",
            "phase":"building","direction":"up","headline":"\uD83D\uDD3A Unusual buying on XYZ",
            "startedAt":"2027-01-15T08:00:00Z","detectedAt":"2027-01-15T08:00:10Z","alertedAt":null,
            "updatedAt":"2027-01-15T08:00:10Z","endedAt":null,"endReason":null,
            "priceChangePct":10.000000000000009,"peakPriceChangePct":10.000000000000009,
            "volumeMultiple":8.0,"windowSeconds":10,"buySharePct":60.0,"strength":8.0,
            "venues":[{"exchange":"binance","pair":"XYZUSDT","priceChangePct":10.000000000000009,
            "volumeMultiple":8.0,"url":"https://www.binance.com/en/trade/XYZ_USDT?type=spot"}],
            "market":{"medianChangePct":10.000000000000009,"btcChangePct":null,"ethChangePct":null},
            "chartUrl":"https://www.tradingview.com/chart/?symbol=BINANCE:XYZUSDT","listedAt":null,
            "dataInterrupted":false}""";
    private static final String MEMORY = """
            {"leadSymbol":"XYZUSDT","startPrices":{"XYZUSDT":100.0},"peakPrice":110.0,
            "peakVolume":0.0,"lastExtremeMs":1800000001000,"lastDetectionMs":1800000010000,
            "interruptedSinceMs":-1,"marketAtStart":{"XYZ":100.0},"buyVolume":6000.0,
            "totalVolume":10000.0,"pastStartMs":-1,"highest":null,"lowest":null,
            "afterOpposite":false}""";

    @Test
    void goesOnWithWhatWasStoredBefore() {
        TrackedEvent report = goOn("XYZ", "XYZ", 1);

        assertEquals("XYZ", report.event().coin());
        assertEquals(100, report.event().startPrice());
        assertEquals(112, report.event().price());
        assertEquals("XYZUSDT", report.memory().leadSymbol());
    }

    /** One that was named and priced by its base goes on as the coin, in prices for one of it. */
    @Test
    void goesOnWithACoinThatHasAnotherNameNow() {
        TrackedEvent report = goOn("1000CAT", "CAT", 1_000);

        assertEquals("CAT", report.event().coin());
        assertEquals("\uD83D\uDD3A Unusual buying on CAT", report.event().headline());
        assertEquals(0.1, report.event().startPrice(), 1e-12);
        assertEquals(0.112, report.event().price(), 1e-12);
        assertEquals("1000CATUSDT", report.memory().leadSymbol());
    }

    private static TrackedEvent goOn(String base, String ticker, double units) {
        Instrument pair = new Instrument("binance", base + "USDT", base, "USDT");
        CoinTable coins = new CoinTable(Set.of("USDT"), Set.of(), Set.of(), Map.of(),
                units == 1 ? Map.of() : Map.of(base, new Rename(ticker, units)));
        CoinIdentity identity = new CoinIdentity(List.of("binance", "bybit"),
                new CoinRules(Set.of(), Set.of()));
        EventBook book = new EventBook(new DetectionSettings(
                List.of(new Window(10, 0.01, 0.004, 0.0015, 0.0015, 0.8)), 250_000, 25_000, 10, 5,
                0.6, 1, 2, 6, 12, 0.5, 0.25, new BusyPeriods(3, 60, 0.15, 2)),
                identity, Map.of("binance", coins), UUID::randomUUID);
        Event stored = EventJson.readEvent(EVENT.replace("XYZ", base));
        EventMemory memory = EventJson.readMemory(MEMORY.replace("XYZ", base));
        assertNull(memory.exchange());
        assertNull(memory.ticker());

        book.resume(List.of(new TrackedEvent(stored, memory)));
        TrackedEvent report = book.second(T0 + 12_000, List.of(), new AllPrices(
                Map.of("binance", new Source(new OnePair(pair, T0 + 12_000), coins, true)), identity))
                .getFirst();

        assertEquals(stored.id(), report.event().id());
        assertEquals(12, report.event().priceChangePct(), 1e-9);
        assertEquals(12, report.event().peakPriceChangePct(), 1e-9);
        assertFalse(report.event().dataInterrupted());
        assertEquals("binance", report.memory().exchange());
        assertEquals(ticker, report.memory().ticker());
        assertEquals(report.memory(), EventJson.readMemory(EventJson.write(report.memory())));
        return report;
    }

    /** At 112. */
    private record OnePair(Instrument pair, long nowMs) implements Prices {

        @Override
        public double price(Instrument of) {
            return 112;
        }

        @Override
        public double priceAt(Instrument of, long ms) {
            return ms <= nowMs ? 112 : Double.NaN;
        }

        @Override
        public double buyVolume(Instrument of, long fromMs, long toMs) {
            return 600;
        }

        @Override
        public double volume(Instrument of, long fromMs, long toMs) {
            return 1_000;
        }

        @Override
        public double dayVolume(Instrument of) {
            return 1_000_000;
        }

        @Override
        public boolean isEvaluated(Instrument of) {
            return true;
        }

        @Override
        public boolean canDetect(Instrument of) {
            return true;
        }

        @Override
        public Set<Instrument> pairsOf(String coin) {
            return coin.equals(pair.base()) ? Set.of(pair) : Set.of();
        }

        @Override
        public boolean isNew(String coin) {
            return false;
        }

        @Override
        public Map<String, Instrument> liquid() {
            return Map.of(pair.base(), pair);
        }

        @Override
        public Set<String> cryptoMarket() {
            return Set.of(pair.base());
        }
    }
}

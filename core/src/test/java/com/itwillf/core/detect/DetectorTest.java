package com.itwillf.core.detect;

import static com.itwillf.core.detect.Trading.pair;
import static com.itwillf.core.detect.TradingFloor.BTC;
import static com.itwillf.core.detect.TradingFloor.COIN;
import static com.itwillf.core.detect.TradingFloor.ETH;
import static com.itwillf.core.detect.TradingFloor.VOLUME;
import static com.itwillf.core.detect.TradingFloor.coin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.coin.Quote;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** What single numbers of the settings do is in {@link DetectorMinimumsTest}. */
class DetectorTest {

    private static final Instrument WBTC = pair("WBTC", "USDT");
    private static final Instrument NEW = pair("NEW", "USDT");

    private final TradingFloor floor = new TradingFloor();
    private final Trading trading = floor.trading;

    @Test
    void aTickerCostsWhatItsLargestKnownPairSays() {
        Instrument small = pair("1000CAT", "USDC");
        Instrument large = pair("1000CAT", "USDT");
        Instrument old = pair("OLD", "USDT");
        Instrument renamed = pair("OLDER", "USDT");
        Set<Instrument> all = Set.of(small, large, old, renamed);
        Detector detector = new Detector(TestSettings.DEFAULT, new CoinTable(
                Set.of("USDT", "USDC"), Set.of(), Set.of(), Map.of(), Map.of(
                        "1000CAT", new Rename("CAT", 1_000), "OLDER", new Rename("OLD", 1))), null);
        long second = Trading.START;
        detector.closed(new ClosedSecond("binance", 0, second, all, Map.of(
                small, bar(7, 1), large, bar(8, 5), old, bar(1, 1), renamed, bar(1, 1)), Set.of()));
        detector.closed(new ClosedSecond("binance", 0, second + 1_000, all, Map.of(), Set.of()));

        Map<String, Quote> quotes = detector.quotes();
        assertEquals(Set.of("CAT", "OLD"), quotes.keySet());
        assertEquals(new Quote(0.008, second), quotes.get("CAT"));
        assertTrue(Double.isNaN(quotes.get("OLD").price()));
        assertEquals(Set.of("OLD"), detector.sharedTickers());

        detector.closed(new ClosedSecond("binance", 0, second + 2_000, all, Map.of(),
                Set.of(large)));
        assertEquals(new Quote(0.007, second), detector.quotes().get("CAT"));
    }

    @Test
    void aMoveCanBeDetectedOnceTheShortestWindowIsWhole() {
        Prices prices = floor.detector.prices();
        floor.run(60);
        assertFalse(prices.isEvaluated(COIN) || prices.canDetect(COIN), "not ready");

        floor.open();
        assertTrue(prices.isEvaluated(COIN) && prices.canDetect(COIN));

        floor.unknown.add(COIN);
        floor.run(1);
        floor.unknown.clear();
        floor.run(9);
        assertTrue(prices.isEvaluated(COIN));
        assertFalse(prices.canDetect(COIN), "a second is missing");
        floor.run(1);
        assertTrue(prices.canDetect(COIN));

        trading.add(NEW, 1, VOLUME);
        floor.ready(Set.of(NEW));
        floor.run(20);
        assertTrue(prices.isEvaluated(NEW));
        assertFalse(prices.canDetect(NEW), "nothing is normal for it");
        assertFalse(prices.isEvaluated(pair("NONE", "USDT")));
    }

    private static Bar bar(double price, double volume) {
        return new Bar(price, price, price, price, volume, volume, 1);
    }

    @Test
    void quietMarketDetectsNothing() {
        floor.open();

        assertEquals(List.of(), floor.run(3_600));
    }

    @Test
    void pumpInEachWindow() {
        floor.open();
        for (DetectionSettings.Window window : TestSettings.DEFAULT.windows()) {
            int seconds = window.seconds();
            trading.move(COIN, 0.04, seconds);
            trading.volume(COIN, 10, seconds);

            List<Detection> found = floor.run(seconds + 5);

            assertEquals(Set.of(COIN), pairs(found));
            assertTrue(found.stream().anyMatch(d -> d.windowSeconds() == seconds && d.price()),
                    () -> seconds + " s: " + found);
            floor.run(400);
        }
    }

    @Test
    void aPumpIsFoundAsSoonAsItMeetsTheConditions() {
        for (DetectionSettings.Window window : TestSettings.DEFAULT.windows()) {
            int seconds = window.seconds();
            TradingFloor only = new TradingFloor(
                    DetectorMinimumsTest.with(window, 250_000, 25_000, 2)).open();
            only.trading.volume(COIN, 10, seconds);
            long metMs = 0;
            Detection first = null;
            only.trading.move(COIN, 0.04, seconds);
            for (int i = 0; i < seconds + 5 && first == null; i++) {
                List<Detection> found = only.run(1);
                long nowMs = only.trading.nowMs();
                Prices prices = only.detector.prices();
                double change = prices.price(COIN) / prices.priceAt(COIN, nowMs - seconds * 1_000L) - 1;
                boolean met = change >= window.minMove()
                        && prices.volume(COIN, nowMs - seconds * 1_000L, nowMs) >= 25_000;
                metMs = !met ? 0 : metMs == 0 ? nowMs : metMs;
                first = found.stream().filter(Detection::price).findFirst().orElse(null);
            }

            assertNotNull(first);
            assertEquals(metMs + 2_000, first.atMs());
            assertEquals(metMs - seconds * 1_000L, first.startMs());
            assertEquals(only.detector.prices().priceAt(COIN, first.startMs()), first.startPrice(),
                    first.startPrice() * 0.001);
            assertEquals("C7", first.coin());
            assertTrue(first.dollarPair());
            assertEquals(-1, first.listedAtMs());
            assertTrue(first.priceScore() > 0 && first.volumeScore() > 0);
        }
    }

    @Test
    void aJumpIsConfirmedAfterTwoSeconds() {
        floor.open();
        long jumpMs = trading.nowMs();
        double price = trading.price(COIN);
        trading.move(COIN, 0.05, 1);
        trading.volume(COIN, 50, 60);

        assertEquals(List.of(), floor.run(2));
        Detection first = floor.run(1).getFirst();

        assertEquals(jumpMs + 3_000, first.atMs());
        assertEquals(jumpMs + 1_000 - first.windowSeconds() * 1_000L, first.startMs());
        assertEquals(0.05, first.change(), 0.002);
        assertEquals(price, first.startPrice(), price * 0.002);
        List<Detection> later = floor.run(5);
        assertEquals(5, later.size());
        for (Detection next : later) {
            assertEquals(jumpMs + 1_000 - next.windowSeconds() * 1_000L, next.startMs());
        }
    }

    @Test
    void volumeWithoutPrice() {
        floor.open();
        trading.volume(COIN, 8, 120);

        List<Detection> found = floor.run(120);

        assertEquals(Set.of(COIN), pairs(found));
        for (Detection detection : found) {
            assertTrue(detection.volume());
            assertFalse(detection.price());
        }
        assertEquals(8, found.getLast().multiple(), 1.5);
        assertEquals(0.5, found.getLast().buyShare(), 0.25);
    }

    @Test
    void strayPrint() {
        floor.open();
        for (double change : new double[] {0.1, -0.1}) {
            for (int silence : new int[] {0, 1, 5, 30, 400}) {
                trading.volume(COIN, 15, 1_000);
                floor.run(20);
                trading.print(COIN, change);
                trading.silent(COIN, silence + 1);

                List<Detection> found = floor.run(800);

                assertEquals(0, found.stream().filter(Detection::price).count(),
                        () -> silence + " s: " + found.stream().filter(Detection::price).findFirst());
                found.forEach(detection -> assertEquals(0, detection.priceScore(), 4));
            }
        }
    }

    @Test
    void strayPrintAtTheUsualVolume() {
        floor.open();
        for (double change : new double[] {0.1, -0.1}) {
            for (int silence : new int[] {0, 1, 5, 30, 400}) {
                trading.print(COIN, change);
                trading.silent(COIN, silence + 1);

                assertEquals(List.of(), floor.run(800), silence + " s");
            }
        }
    }

    @Test
    void jumpAcrossAGap() {
        floor.open();
        for (int silence : new int[] {0, 20}) {
            floor.unknown.add(COIN);
            trading.move(COIN, 0.06, 1);
            trading.silent(COIN, 180 + silence);
            floor.run(180);
            floor.unknown.clear();

            assertEquals(List.of(), floor.run(700));
        }
    }

    @Test
    void wholeMarketFalls() {
        floor.open();
        trading.pairs().forEach(pair -> trading.move(pair, -0.08, 300));

        List<Detection> found = floor.run(320);

        assertEquals(Set.of(BTC, ETH), pairs(onThePage(found)));
        // What is left of the others is noise.
        found.stream().filter(d -> !Set.of(BTC, ETH).contains(d.pair()))
                .forEach(d -> assertTrue(d.strength() < 2, () -> "" + d));
    }

    @Test
    void trackers() {
        trading.add(WBTC, 50_000, VOLUME);
        floor.open();
        trading.move(BTC, -0.04, 60);
        trading.move(WBTC, -0.04, 60);
        assertEquals(Set.of(BTC), pairs(floor.run(400)));

        trading.move(WBTC, -0.04, 60);
        trading.volume(WBTC, 5, 60);
        assertEquals(Set.of(WBTC), pairs(onThePage(floor.run(400))));

        // It stays behind, but has not moved itself.
        trading.move(BTC, -0.04, 60);
        assertEquals(Set.of(BTC), pairs(floor.run(400)));
    }

    @Test
    void theLeadersHaveTheirOwnPriceFloor() {
        DetectionSettings usual = TestSettings.DEFAULT;
        // Above what is normal for any of them, so that only the floors decide.
        List<DetectionSettings.Window> windows = usual.windows().stream().map(window ->
                new DetectionSettings.Window(window.seconds(), window.minMove(), window.minMoveLeader(),
                        0.05, 0.02, 1)).toList();
        TradingFloor own = new TradingFloor(new DetectionSettings(windows, usual.minDayVolumeUsd(),
                usual.minWindowVolumeUsd(), usual.minWindowTrades(), usual.minVolumeMultiple(),
                usual.volumeFloor(), usual.volumeFactor(), usual.confirmSeconds(), usual.pageBar(),
                usual.alertBar(), usual.alertMove(), usual.secondExchangeBonus(), usual.busyPeriods()));
        own.open();
        for (Instrument pair : List.of(BTC, ETH, COIN)) {
            own.trading.move(pair, 0.04, 10);
        }

        List<Detection> found = own.run(12);

        for (Instrument pair : List.of(BTC, ETH, COIN)) {
            double score = found.stream().filter(d -> d.pair().equals(pair))
                    .mapToDouble(Detection::priceScore).max().orElseThrow();
            assertEquals(pair.equals(COIN) ? 0.8 : 2, score, 0.3, pair.symbol());
        }
    }

    @Test
    void whatOthersDoDoesNotMakeAVolumeStronger() {
        trading.add(WBTC, 50_000, VOLUME);
        floor.open();
        trading.move(BTC, -0.2, 10);
        trading.volume(WBTC, 10, 10);

        List<Detection> still = floor.run(400).stream().filter(d -> d.pair().equals(WBTC)).toList();

        assertFalse(still.isEmpty());
        assertTrue(still.stream().noneMatch(Detection::price), () -> "" + still);
        // Its price is no reason, however far BTC went without it.
        assertTrue(still.stream().allMatch(d -> d.priceScore() < 1), () -> "" + still);
        assertEquals(List.of(), onThePage(still));
    }

    @Test
    void aTrackerOfACoinThatHardlyTradesFollowsItsGroup() {
        Instrument tripled = pair("S1X", "USDT");
        trading.add(tripled, 10, 10 * VOLUME);
        trading.add(stock(1), 100, 0.5);
        IntStream.rangeClosed(2, 8).forEach(i -> trading.add(stock(i), 100, 10 * VOLUME));
        floor.open();
        assertFalse(floor.detector.prices().liquid().containsKey("S1B"));

        IntStream.rangeClosed(2, 8).forEach(i -> trading.move(stock(i), 0.02, 60));
        trading.move(tripled, 0.0612, 60);
        assertEquals(List.of(), onThePage(floor.run(400)));

        trading.move(tripled, 0.06, 60);
        assertEquals(Set.of(tripled), pairs(onThePage(floor.run(400))));
    }

    @Test
    void stocksOpenTogether() {
        IntStream.rangeClosed(1, 8).forEach(i -> trading.add(stock(i), 100, 5 * VOLUME));
        floor.open();
        IntStream.rangeClosed(1, 8).forEach(i -> {
            trading.move(stock(i), i == 3 ? 0.08 : 0.03, 60);
            trading.volume(stock(i), 10, 60);
        });

        assertEquals(Set.of(stock(3)), pairs(onThePage(floor.run(400))));

        IntStream.rangeClosed(1, 8).forEach(i -> trading.move(stock(i), 0.03, 60));
        assertEquals(List.of(), onThePage(floor.run(400)));
    }

    @Test
    void stocksOfAnotherExchange() {
        TradingFloor other = floorWithStocks(10, null);
        TradingFloor few = floorWithStocks(3, other);

        moveStocks(other, 10);
        moveStocks(few, 3);
        assertEquals(List.of(), onThePage(runBoth(other, few, 400)));

        moveStocks(other, 10);
        moveStocks(few, 3);
        few.trading.move(stock(3), 0.08, 60);
        assertEquals(Set.of(stock(3)), pairs(onThePage(runBoth(other, few, 400))));

        // The other one is silent for 5 s, so nobody can tell what stocks do.
        few.run(5);
        few.trading.move(stock(3), 0.08, 60);
        assertEquals(List.of(), few.run(60));
    }

    /** Its first seconds may come after the others have begun, as after a deploy. */
    @Test
    void stocksWaitForTheOtherExchangeToBeReady() {
        TradingFloor other = new TradingFloor();
        TradingFloor few = floorWithStocks(3, other);

        moveStocks(few, 3);

        assertEquals(List.of(), few.run(400));
    }

    @Test
    void stocksOfAnotherExchangeThatIsAheadAreOfTheSameSecond() {
        TradingFloor other = floorWithStocks(10, null);
        TradingFloor few = floorWithStocks(3, other);
        other.run(20);

        IntStream.rangeClosed(1, 10).forEach(i -> other.trading.move(stock(i), 0.05, 1));
        other.run(1);
        few.run(20);
        IntStream.rangeClosed(1, 3).forEach(i -> few.trading.move(stock(i), 0.05, 1));

        assertEquals(List.of(), onThePage(runBoth(other, few, 400)));
    }

    @Test
    void enoughStocksOfItsOwn() {
        TradingFloor silent = floorWithStocks(10, null);
        TradingFloor enough = floorWithStocks(5, silent);
        enough.run(60);

        moveStocks(enough, 5);
        assertEquals(List.of(), onThePage(enough.run(400)));

        moveStocks(enough, 5);
        enough.trading.move(stock(3), 0.08, 60);
        assertEquals(Set.of(stock(3)), pairs(onThePage(enough.run(400))));
    }

    @Test
    void theOtherExchangeMustHaveTheSameWindows() {
        DetectionSettings shorter = DetectorMinimumsTest.with(
                TestSettings.DEFAULT.windows().getFirst(), 250_000, 25_000, 2);

        assertThrows(IllegalArgumentException.class,
                () -> new TradingFloor(shorter, floor.detector));
    }

    /** @param other whose stocks these are compared with if they are too few; or null */
    private static TradingFloor floorWithStocks(int count, TradingFloor other) {
        TradingFloor floor = new TradingFloor(TestSettings.DEFAULT,
                other == null ? null : other.detector);
        IntStream.rangeClosed(1, count)
                .forEach(i -> floor.trading.add(stock(i), 100, 5 * VOLUME));
        return floor.open();
    }

    private static void moveStocks(TradingFloor floor, int count) {
        IntStream.rangeClosed(1, count).forEach(i -> floor.trading.move(stock(i), 0.03, 60));
    }

    /** What the second one finds. */
    private static List<Detection> runBoth(TradingFloor other, TradingFloor floor, int seconds) {
        List<Detection> found = new ArrayList<>();
        for (int i = 0; i < seconds; i++) {
            other.run(1);
            found.addAll(floor.run(1));
        }
        return found;
    }

    /** It belongs to the market until the next survey, and so do its normals. */
    @Test
    void aCoinThatFallsBelowTheMinimumDoesNotTearTheMarketApart() {
        IntStream.rangeClosed(1, 4).forEach(i -> trading.add(stock(i), 100, VOLUME));
        Instrument falling = stock(5);
        trading.add(falling, 100, 2.5);
        // $100,000 of its past day leave that 8 minutes from now, and $216,000 remain.
        Bar large = new Bar(100, 100, 100, 100, 10_000, 10_000, 10);
        floor.detector.history(new BarChunk(Trading.EXCHANGE, 10, trading.nowMs() - 86_400_000 + 7 * 60_000,
                Map.of(falling, new Bar[] {large, large, large, large, large, large})));
        floor.open();
        assertTrue(floor.detector.prices().liquid().containsKey("S5B"));

        trading.volume(stock(1), 20, 1_000);
        floor.run(60);
        for (int second = 0; second < 600; second++) {
            int at = second;
            assertTrue(pairs(floor.run(1)).contains(stock(1)), () -> "after " + at + " s");
        }
        assertFalse(floor.detector.prices().liquid().containsKey("S5B"));
    }

    /** Nobody needed what is typical before. */
    @Test
    void aPairWithAShortHistoryIsJudgedByWhatIsTypicalAtOnce() {
        Instrument late = pair("C7", "USDC");
        TradingFloor only = floorWithAShortHistoryOf(late);
        only.ready(only.trading.pairs());
        // Ends 10 s into a minute.
        only.run(310);

        only.trading.volume(late, 100, 60);

        assertEquals(Set.of(late), pairs(only.run(20)));
    }

    @Test
    void whatIsTypicalCountsAsSoonAsItIsKnown() {
        Instrument late = pair("C7", "USDC");
        TradingFloor only = floorWithAShortHistoryOf(late);
        only.ready(Set.of(late));
        only.run(310);
        only.trading.volume(late, 100, 60);
        assertEquals(List.of(), only.run(40));

        only.ready(Set.of(BTC, ETH, coin(1), coin(2), coin(3), coin(4)));

        assertEquals(Set.of(late), pairs(only.run(5)));
    }

    /** With 5-minute windows only. 3 hours are too few for a normal of those. */
    private static TradingFloor floorWithAShortHistoryOf(Instrument late) {
        Window window = TestSettings.DEFAULT.windows().getLast();
        TradingFloor floor = new TradingFloor(DetectorMinimumsTest.with(window, 250_000, 25_000, 2));
        floor.trading.add(late, 7, 30);
        floor.trading.history(floor.trading.pairs().stream().filter(pair -> !pair.equals(late)).toList(),
                24 * 60 + 15).forEach(floor.detector::history);
        floor.trading.history(Set.of(late), 3 * 60).forEach(floor.detector::history);
        return floor;
    }

    @Test
    void newListing() {
        assertFalse(floor.detector.prices().isNew(NEW.base()));
        floor.open();
        assertTrue(floor.detector.prices().isNew(NEW.base()));
        long listedAtMs = trading.nowMs() + 90_000;
        trading.add(NEW, 1, 10 * VOLUME);
        floor.detector.ready(Map.of(NEW, OptionalLong.of(listedAtMs)));
        trading.silent(NEW, 115);
        // Its connection takes a while to deliver it.
        floor.dropped.add(NEW);
        floor.run(70);
        floor.dropped.clear();
        // Trades at a price that nobody knew before, and with a lot of volume.
        assertEquals(List.of(), floor.run(180));
        trading.volume(NEW, 20, 20);
        assertEquals(List.of(), floor.run(20));

        trading.move(NEW, 0.2, 10);
        List<Detection> found = floor.run(20);

        assertTrue(floor.detector.prices().isNew(NEW.base()));
        assertFalse(floor.detector.prices().isNew(COIN.base()));
        assertEquals(Set.of(NEW), pairs(found));
        assertTrue(found.getFirst().strength() >= TestSettings.DEFAULT.pageBar());
        for (Detection detection : found) {
            assertEquals(listedAtMs, detection.listedAtMs());
            assertEquals(Double.NaN, detection.multiple());
            assertTrue(detection.price());
            assertFalse(detection.volume());
        }
    }

    @Test
    void anOpeningPriceIsNotAMove() {
        floor.open();
        trading.add(NEW, 1, 100 * VOLUME);
        floor.detector.ready(Map.of(NEW, OptionalLong.of(trading.nowMs())));
        trading.silent(NEW, 100);
        floor.run(100);

        // The second price is the one it stays at.
        trading.move(NEW, 0.2, 2);
        assertEquals(List.of(), floor.run(400));
    }

    @Test
    void windowsBeginAfterANewListingsFirstTrade() {
        floor.open();
        trading.add(NEW, 1, 100 * VOLUME);
        floor.detector.ready(Map.of(NEW, OptionalLong.of(trading.nowMs())));
        trading.silent(NEW, 100);
        floor.run(100);
        long firstTradeMs = trading.nowMs();

        trading.move(NEW, 0.4, 30);
        List<Detection> found = floor.run(60);

        assertEquals(Set.of(NEW), pairs(found));
        found.forEach(d -> assertTrue(d.startMs() > firstTradeMs, () -> "" + d));
    }

    @Test
    void aTrackerIsNotJudgedWhileItsCoinIsUnknown() {
        trading.add(WBTC, 50_000, VOLUME);
        floor.connections.put(BTC, 1);
        floor.open();
        floor.lag.put(1, 1_000_000);
        floor.run(6);

        trading.move(BTC, -0.04, 30);
        trading.move(WBTC, -0.04, 30);

        assertEquals(List.of(), floor.run(400));
    }

    @Test
    void aNewListingsMinimumCountsFromTheListing() {
        floor.open();
        // $250,000 after 125 s. Its minutes are handed over later than they are traded.
        trading.add(NEW, 1, 2_000);
        floor.detector.ready(Map.of(NEW, OptionalLong.of(trading.nowMs())));
        floor.run(70);
        trading.move(NEW, 0.2, 5);
        trading.volume(NEW, 2, 5);
        assertEquals(List.of(), floor.run(40));
        floor.run(20);

        trading.move(NEW, 0.2, 5);

        assertEquals(Set.of(NEW), pairs(floor.run(20)));
    }

    @Test
    void afterAnHourANewListingHasAnUsualVolume() {
        floor.open();
        floor.run(290);
        trading.add(NEW, 1, VOLUME);
        List<Instrument> only = List.of(NEW);
        trading.history(only, 180).forEach(floor.detector::history);
        floor.detector.ready(Map.of(NEW, OptionalLong.of(trading.nowMs() - 180 * 60_000)));
        floor.run(310);

        // 36 windows of 5 minutes are too few for its own normal.
        trading.volume(NEW, 8, 310);
        List<Detection> found = floor.run(310);

        assertEquals(Set.of(NEW), pairs(found));
        assertEquals(Set.of(10, 30, 60, 300), found.stream().map(Detection::windowSeconds)
                .collect(Collectors.toSet()));
        assertEquals(8, found.getLast().multiple(), 1.5);
        assertTrue(found.getLast().volume());
    }

    @Test
    void otherQuotes() {
        Instrument inBtc = pair("XYZ", "BTC");
        trading.add(inBtc, 0.001, 5 * VOLUME / 50_000);
        floor.open();
        assertEquals(50, floor.detector.prices().price(inBtc), 1);

        double before = floor.detector.prices().price(inBtc);
        trading.move(BTC, 0.03, 30);
        List<Detection> found = onThePage(floor.run(60));
        assertEquals(Set.of(BTC, inBtc), pairs(found));
        Detection moved = found.stream().filter(d -> d.pair().equals(inBtc)
                && d.windowSeconds() == 60).findFirst().orElseThrow();
        assertEquals("XYZ", moved.coin());
        assertFalse(moved.dollarPair());
        assertEquals(before, moved.startPrice(), before * 0.005);
        floor.run(400);

        // Without a rate for 59 s it is, for 61 s it is not evaluated.
        trading.silent(BTC, 100);
        floor.run(50);
        trading.move(inBtc, 0.05, 1);
        assertEquals(Set.of(inBtc), pairs(floor.run(8)));
        assertEquals(1, floor.run(1).size());
        floor.run(1);
        assertEquals(List.of(), floor.run(40));
        assertEquals(Double.NaN, floor.detector.prices().price(inBtc));
    }

    @Test
    void aGapInTheRateIsNotAMove() {
        Instrument inBtc = pair("XYZ", "BTC");
        trading.add(inBtc, 0.001, 5 * VOLUME / 50_000);
        floor.open();
        // In dollars it does not move at all.
        floor.unknown.add(BTC);
        trading.move(BTC, 0.06, 1);
        trading.move(inBtc, 1 / 1.06 - 1, 1);
        floor.run(20);
        floor.unknown.clear();

        assertEquals(List.of(), floor.run(700));
    }

    @Test
    void theSourceOfARateIsJudgedInItsQuoteCurrency() {
        Instrument lira = pair("USDT", "TRY");
        Instrument inLira = pair("XYZ", "TRY");
        trading.add(lira, 40, 100 * VOLUME * 40).add(inLira, 80, 5 * VOLUME * 40);
        floor.open();
        double price = trading.price(lira);
        trading.move(lira, 0.05, 30);
        trading.move(inLira, 0.05, 30);

        List<Detection> found = onThePage(floor.run(60));

        assertEquals(Set.of(lira), pairs(found));
        assertEquals("USDT/TRY", found.getFirst().coin());
        assertEquals(price, found.getFirst().startPrice(), 0.1);
        Prices prices = floor.detector.prices();
        assertEquals(price * 1.05, prices.price(lira), 0.2);
        assertEquals(2, prices.price(inLira), 0.03);
        assertEquals(Set.of(lira), prices.pairsOf("USDT/TRY"));
        assertEquals(Set.of(), prices.pairsOf("USDT"));
        // Volumes are in dollars all the same.
        assertEquals(prices.dayVolume(lira) / prices.dayVolume(inLira), 20, 1);
        assertTrue(prices.dayVolume(lira) < 100 * VOLUME * 87_000 * 1.1);
        long nowMs = trading.nowMs();
        assertEquals(100 * VOLUME * 60 / 1.05, prices.volume(lira, nowMs - 60_000, nowMs), 1e6);
    }

    @Test
    void lateCorrection() {
        floor.open();
        trading.move(COIN, 0.06, 1);
        trading.volume(COIN, 20, 400);
        assertEquals(1, floor.run(20).stream().filter(d -> d.atMs() == trading.nowMs()).count());

        // The second before the jump: only windows that start after it are left.
        floor.detector.unknown(COIN, trading.nowMs() - 21_000);
        List<Detection> found = floor.run(320);

        found.forEach(d -> assertTrue(d.volume() && !d.price(), () -> "" + d));
        assertTrue(found.stream().filter(d -> d.atMs() < trading.nowMs() - 280_000)
                .allMatch(d -> d.windowSeconds() <= 30));
    }

    @Test
    void nothingBeforeReady() {
        trading.history(trading.pairs(), 24 * 60 + 15).forEach(floor.detector::history);
        floor.run(310);
        trading.move(COIN, 0.05, 1);
        assertEquals(List.of(), floor.run(5));

        // The past seconds are there, so it goes on at once.
        floor.ready(trading.pairs());

        assertEquals(Set.of(COIN), pairs(floor.run(3)));
    }

    @Test
    void aSlowConnectionIsComparedWithTheMarketOfItsOwnTime() {
        IntStream.rangeClosed(41, 60).forEach(i -> floor.connections.put(coin(i), 1));
        floor.connections.put(COIN, 1);
        for (int behind : new int[] {4, 9}) {
            TradingFloor slow = new TradingFloor();
            slow.connections.putAll(floor.connections);
            slow.open();
            slow.lag.put(1, behind);
            slow.run(60);
            slow.trading.pairs().forEach(pair -> slow.trading.move(pair, -0.05, 1));

            assertEquals(Set.of(BTC, ETH), pairs(onThePage(slow.run(400))));

            slow.trading.move(COIN, 0.05, 1);
            assertEquals(Set.of(COIN), pairs(slow.run(30)));
        }
    }

    @Test
    void aFallOfTheWholeMarketIsSeenEvenIfMostCoinsRunBehind() {
        for (int behind = 1; behind <= 5; behind++) {
            TradingFloor slow = new TradingFloor();
            IntStream.rangeClosed(1, 40).forEach(i -> slow.connections.put(coin(i), 1));
            slow.open();
            slow.lag.put(1, behind);
            slow.run(60);

            slow.trading.pairs().forEach(pair -> slow.trading.move(pair, -0.05, 1));

            assertEquals(Set.of(BTC, ETH), pairs(onThePage(slow.run(400))), behind + " s behind");
        }
    }

    @Test
    void aRateThatRunsBehindIsNotAMove() {
        Instrument inBtc = pair("XYZ", "BTC");
        for (int behind = 1; behind <= 6; behind++) {
            for (Instrument late : List.of(BTC, inBtc)) {
                TradingFloor slow = new TradingFloor();
                slow.trading.add(inBtc, 0.001, 5 * VOLUME / 50_000);
                slow.connections.put(late, 1);
                openWithLag(slow, behind);

                // It does not move in dollars.
                slow.trading.move(BTC, 0.05, 1);
                slow.trading.move(inBtc, 1 / 1.05 - 1, 1);

                assertEquals(Set.of(BTC), pairs(onThePage(slow.run(400))),
                        late.symbol() + " " + behind + " s behind");
            }
        }
    }

    @Test
    void aTrackerWhoseCoinRunsBehindDoesNotBreakAway() {
        for (int behind = 1; behind <= 6; behind++) {
            for (Instrument late : List.of(BTC, WBTC)) {
                TradingFloor slow = new TradingFloor();
                slow.trading.add(WBTC, 50_000, 5 * VOLUME);
                slow.connections.put(late, 1);
                openWithLag(slow, behind);

                slow.trading.move(BTC, -0.03, 1);
                slow.trading.move(WBTC, -0.03, 1);

                assertEquals(Set.of(BTC), pairs(slow.run(400)),
                        late.symbol() + " " + behind + " s behind");
            }
        }
    }

    @Test
    void stocksThatAllRunBehindAreComparedWithEachOther() {
        for (int behind = 1; behind <= 6; behind++) {
            TradingFloor slow = new TradingFloor();
            IntStream.rangeClosed(1, 8).forEach(i -> {
                slow.trading.add(stock(i), 100, 5 * VOLUME);
                slow.connections.put(stock(i), 1);
            });
            openWithLag(slow, behind);

            IntStream.rangeClosed(1, 8).forEach(i -> {
                slow.trading.move(stock(i), 0.03, 60);
                slow.trading.volume(stock(i), 10, 60);
            });
            assertEquals(List.of(), onThePage(slow.run(400)), behind + " s behind");

            slow.trading.move(stock(3), 0.05, 30);
            assertEquals(Set.of(stock(3)), pairs(onThePage(slow.run(60))), behind + " s behind");
        }
    }

    @Test
    void aFewFreshCoinsAreNotTheMarket() {
        for (int behind = 1; behind <= 6; behind++) {
            TradingFloor slow = new TradingFloor();
            IntStream.rangeClosed(1, 57).forEach(i -> slow.connections.put(coin(i), 1));
            openWithLag(slow, behind);

            slow.trading.pairs().forEach(pair -> slow.trading.move(pair, -0.05, 30));
            assertEquals(Set.of(BTC, ETH), pairs(onThePage(slow.run(400))), behind + " s behind");

            slow.trading.move(COIN, 0.05, 1);
            assertEquals(Set.of(COIN), pairs(onThePage(slow.run(30))), behind + " s behind");
        }
    }

    @Test
    void theMarketIsWholeAsSoonAsEveryConnectionHasDelivered() {
        IntStream.rangeClosed(4, 60).forEach(i -> floor.connections.put(coin(i), i % 3));
        trading.history(trading.pairs(), 24 * 60 + 15).forEach(floor.detector::history);
        floor.ready(trading.pairs());

        floor.run(1);

        assertEquals(60, floor.detector.prices().cryptoMarket().size());
    }

    @Test
    void aDeadConnectionDoesNotCountInTheMarket() {
        // More than half of the coins.
        IntStream.rangeClosed(1, 40).filter(i -> i != 7)
                .forEach(i -> floor.connections.put(coin(i), 1));
        floor.open();
        floor.lag.put(1, 1_000_000);
        floor.run(6);

        trading.pairs().forEach(pair -> trading.move(pair, -0.08, 60));

        assertEquals(Set.of(BTC, ETH), pairs(onThePage(floor.run(400))));
    }

    @Test
    void aPairThatMovesOrComesBackHasAGap() {
        floor.connections.put(BTC, 1);
        floor.open();
        floor.dropped.add(COIN);
        trading.move(COIN, 0.06, 1);
        floor.run(5);
        assertEquals(Double.NaN, floor.detector.prices().price(COIN));
        floor.dropped.clear();
        floor.connections.put(COIN, 1);

        assertEquals(List.of(), floor.run(400));
        assertEquals(trading.price(COIN), floor.detector.prices().price(COIN), 0.01);

        trading.move(COIN, 0.05, 1);
        assertEquals(Set.of(COIN), pairs(floor.run(5)));
    }

    @Test
    void theStrongestComesFirst() {
        floor.open();
        trading.move(coin(1), 0.05, 1);
        trading.move(coin(2), -0.09, 1);
        trading.move(coin(3), 0.07, 1);
        floor.run(2);

        List<Detection> found = floor.run(1);

        assertEquals(List.of("C2", "C3", "C1"), found.stream().map(Detection::coin).toList());
        assertTrue(found.getFirst().change() < 0);
    }

    /** Otherwise the same history would give other events in every run. */
    @Test
    void theOrderInWhichPairsAreFirstSeenChangesNothing() {
        List<Instrument> order = new ArrayList<>(trading.pairs());
        TradingFloor reversed = new TradingFloor();
        order.forEach(pair -> floor.ready(Set.of(pair)));
        order.reversed().forEach(pair -> reversed.ready(Set.of(pair)));

        List<List<Detection>> found = Stream.of(floor, reversed).map(each -> {
            each.open();
            each.trading.move(COIN, 0.05, 300);
            each.trading.volume(COIN, 10, 300);
            return each.run(600);
        }).toList();

        assertFalse(found.getFirst().isEmpty());
        assertEquals(found.getFirst(), found.getLast());
    }

    @Test
    void whatPricesSay() {
        Instrument second = pair("C7", "USDC");
        trading.add(second, 7, VOLUME / 10).add(WBTC, 50_000, VOLUME)
                .add(pair("EUR", "USDT"), 1.1, VOLUME).add(stock(1), 5, VOLUME)
                .add(pair("TINY", "USDT"), 1, 1);
        floor.open();
        floor.script(COIN, i -> new Bar(i + 1, i + 1, i + 1, i + 1, 30, 10, 1));
        Prices prices = floor.detector.prices();
        floor.run(400);
        long nowMs = trading.nowMs();

        assertEquals(400, prices.price(COIN));
        assertEquals(400, prices.priceAt(COIN, nowMs));
        assertEquals(40, prices.priceAt(COIN, nowMs - 360_000));
        assertEquals(Double.NaN, prices.priceAt(COIN, nowMs - 500_000));
        assertEquals(Double.NaN, prices.priceAt(COIN, nowMs + 1_000));
        assertEquals(40 * 360, prices.volume(COIN, nowMs - 360_000, nowMs), 1e-3);
        assertEquals(300, prices.buyVolume(COIN, nowMs - 20_000, nowMs - 10_000), 1e-3);
        floor.detector.unknown(COIN, nowMs - 15_000);
        assertEquals(Double.NaN, prices.volume(COIN, nowMs - 20_000, nowMs));
        assertEquals(400, prices.volume(COIN, nowMs - 10_000, nowMs), 1e-3);
        assertEquals(Double.NaN, prices.price(pair("NONE", "USDT")));

        assertEquals(Set.of(COIN, second), prices.pairsOf("C7"));
        assertEquals(Set.of(), prices.pairsOf("NONE"));
        assertEquals(COIN, prices.liquid().get("C7"));
        assertEquals(65, prices.liquid().size(), () -> "" + prices.liquid());
        assertTrue(prices.liquid().keySet().containsAll(Set.of("BTC", "WBTC", "EUR", "S1B")));
        assertEquals(IntStream.rangeClosed(1, 60).mapToObj(i -> "C" + i)
                .collect(Collectors.toSet()), prices.cryptoMarket());
    }

    private static void openWithLag(TradingFloor floor, int secondsBehind) {
        floor.open();
        floor.lag.put(1, secondsBehind);
        floor.run(60);
    }

    private static Instrument stock(int number) {
        return pair("S" + number + "B", "USDT");
    }

    private static Set<Instrument> pairs(List<Detection> detections) {
        return detections.stream().map(Detection::pair).collect(Collectors.toSet());
    }

    /** Weaker ones never open an event. */
    private static List<Detection> onThePage(List<Detection> detections) {
        return detections.stream()
                .filter(d -> d.strength() >= TestSettings.DEFAULT.pageBar()).toList();
    }
}

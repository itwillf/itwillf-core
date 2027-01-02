package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.detect.TestSettings;
import com.itwillf.core.event.AllPrices.Source;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntToDoubleFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Times are seconds after T0. XYZ costs 100 until a test says otherwise. */
class EventBookTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final Instrument XYZ = pair("XYZ", "USDT");
    private static final Instrument XYZ_BTC = pair("XYZ", "BTC");
    private static final Instrument XYZ_TRY = pair("XYZ", "TRY");
    private static final Instrument OTHER = pair("OTHER", "USDT");
    private static final Instrument BTC = pair("BTC", "USDT");
    private static final Instrument ETH = pair("ETH", "USDT");
    private static final int MINUTE = 60;

    private static final Instrument ON_BYBIT = new Instrument("bybit", "XYZUSDT", "XYZ", "USDT");
    private static final CoinTable BINANCE_COINS = new CoinTable(Set.of("USDT"), Set.of(), Set.of(),
            Map.of(), Map.of("1000CAT", new Rename("CAT", 1_000)));
    private static final CoinTable BYBIT_COINS = new CoinTable(Set.of("USDT"), Set.of(), Set.of(),
            Map.of(), Map.of());

    private final FakePrices prices = new FakePrices();
    private final FakePrices bybit = new FakePrices();
    private CoinIdentity identity = newIdentity();
    private final List<TrackedEvent> reports = new ArrayList<>();
    private EventBook book = newBook(1);
    private Prices all = allPrices();

    private static Instrument pair(String base, String quote) {
        return new Instrument("binance", base + quote, base, quote);
    }

    private EventBook newBook(long firstId) {
        return newBook(firstId, TestSettings.DEFAULT);
    }

    private EventBook newBook(long firstId, DetectionSettings settings) {
        long[] next = {firstId};
        Supplier<UUID> ids = () -> new UUID(0, next[0]++);
        Map<String, CoinTable> tables = new LinkedHashMap<>();
        tables.put("binance", BINANCE_COINS);
        tables.put("bybit", BYBIT_COINS);
        return new EventBook(settings, identity, tables, ids);
    }

    private static CoinIdentity newIdentity() {
        return new CoinIdentity(List.of("binance", "bybit"), new CoinRules(Set.of(), Set.of()));
    }

    private Prices allPrices() {
        return new AllPrices(Map.of("binance", new Source(prices, BINANCE_COINS, true),
                "bybit", new Source(bybit, BYBIT_COINS, true)), identity);
    }

    @BeforeEach
    void watchPairs() {
        prices.watch("XYZ", XYZ, 100);
        prices.watch("XYZ", XYZ_BTC, 100);
        prices.watch("XYZ", XYZ_TRY, 100);
        for (Instrument pair : List.of(OTHER, BTC, ETH)) {
            prices.watch(pair.base(), pair, 100);
            prices.liquid.put(pair.base(), pair);
        }
        prices.liquid.put("XYZ", XYZ);
        prices.crypto.add("OTHER");
        bybit.watch("ELSE", new Instrument("bybit", "ELSEUSDT", "ELSE", "USDT"), 100);
    }

    // Detections

    private static long ms(int second) {
        return T0 + second * 1_000L;
    }

    private static Instant at(int second) {
        return Instant.ofEpochMilli(ms(second));
    }

    /** Of the price, in the 10 s until this second. */
    private static Detection move(Instrument pair, int second, double change, double strength) {
        return detection(pair, second, 10, change, true, false, strength);
    }

    private static Detection busy(Instrument pair, int second, double strength) {
        return detection(pair, second, 10, 0, false, true, strength);
    }

    private static Detection detection(Instrument pair, int second, int window, double change,
                                       boolean price, boolean volume, double strength) {
        boolean dollars = pair.quote().equals("USDT");
        return new Detection(pair, pair.base(), window, ms(second - window), ms(second), 100,
                change, price, volume, price ? strength : 0, volume ? strength : 0, strength, 8,
                0.6, dollars, -1);
    }

    private static Detection from(double startPrice, Detection d) {
        return new Detection(d.pair(), d.coin(), d.windowSeconds(), d.startMs(), d.atMs(),
                startPrice, d.change(), d.price(), d.volume(), d.priceScore(), d.volumeScore(),
                d.strength(), d.multiple(), d.buyShare(), d.dollarPair(), d.listedAtMs());
    }

    // Seconds

    private List<TrackedEvent> second(int second, Detection... detections) {
        prices.now(ms(second));
        bybit.now(ms(second));
        List<TrackedEvent> changed = book.second(ms(second), List.of(detections), all);
        reports.addAll(changed);
        return changed;
    }

    private List<TrackedEvent> second(int second, double price, Detection... detections) {
        prices.set(XYZ, ms(second), price);
        return second(second, detections);
    }

    /** Every second after the first until the last, with a weak detection of XYZ in each. */
    private void keepAlive(int from, int to) {
        for (int s = from + 1; s <= to; s++) {
            second(s, move(XYZ, s, 0.02, 1));
        }
    }

    private void pass(int from, int to) {
        for (int s = from + 1; s <= to; s++) {
            second(s);
        }
    }

    /** From 100 at 0 to 110 at 10, where it is detected. */
    private Event pump(double strength) {
        for (int s = 1; s < 10; s++) {
            second(s, 100 + s);
        }
        List<TrackedEvent> opened = second(10, 110, move(XYZ, 10, 0.1, strength));
        assertEquals(1, opened.size());
        return opened.getFirst().event();
    }

    private Event busyEvent() {
        prices.trades(XYZ, ms(0), 10_000);
        return second(10, busy(XYZ, 10, 8)).getFirst().event();
    }

    /** A new book goes on with what was reported so far. */
    private void restart() {
        Map<UUID, TrackedEvent> stored = new LinkedHashMap<>();
        reports.forEach(report -> stored.put(report.event().id(), report));
        book = newBook(stored.size() + 1);
        book.resume(List.copyOf(stored.values()));
    }

    private TrackedEvent last() {
        return reports.getLast();
    }

    private Event lastEvent() {
        return last().event();
    }

    /** The last state of each event, in the order they were opened. */
    private List<Event> events() {
        Map<UUID, Event> latest = new LinkedHashMap<>();
        reports.forEach(report -> latest.put(report.event().id(), report.event()));
        return List.copyOf(latest.values());
    }

    // Rule 1

    @Test
    void aDetectionAtThePageBarOpensAnEvent() {
        second(9, 109, move(XYZ, 9, 0.09, 5.99));
        assertTrue(reports.isEmpty());

        Event event = second(10, 110, move(XYZ, 10, 0.1, 6)).getFirst().event();

        assertEquals(new UUID(0, 1), event.id());
        assertEquals("XYZ", event.coin());
        assertEquals(Level.MOVE, event.level());
        assertEquals(Phase.BUILDING, event.phase());
        assertEquals(Direction.UP, event.direction());
        assertEquals("🔺 Unusual buying on XYZ", event.headline());
        assertEquals(at(0), event.startedAt());
        assertEquals(at(10), event.detectedAt());
        assertEquals(at(10), event.updatedAt());
        assertNull(event.alertedAt());
        assertNull(event.endedAt());
        assertNull(event.endReason());
        assertNull(event.listedAt());
        assertEquals(10, event.priceChangePct(), 1e-9);
        assertEquals(10, event.peakPriceChangePct(), 1e-9);
        assertEquals(8.0, event.volumeMultiple());
        assertEquals(10, event.windowSeconds());
        assertEquals(60, event.buySharePct(), 1e-9);
        assertEquals(6, event.strength());
        assertFalse(event.dataInterrupted());
        assertEquals(Links.chart(XYZ), event.chartUrl());
        assertEquals(1, event.venues().size());
        assertEquals(Links.trade(XYZ), event.venues().getFirst().url());
        assertEquals(Map.of("XYZUSDT", 100.0, "XYZBTC", 100.0, "XYZTRY", 100.0),
                last().memory().startPrices());
    }

    @Test
    void aCoinHasOneOpenEventAndCoinsAreSeparate() {
        pump(8);
        second(11, move(XYZ, 11, 0.1, 9), move(OTHER, 11, 0.05, 8));

        assertEquals(List.of("XYZ", "OTHER"), events().stream().map(Event::coin).toList());
    }

    @Test
    void aFirstHourWithoutUsualVolumeShowsNoMultiple() {
        Detection listed = new Detection(XYZ, "XYZ", 10, ms(0), ms(10), 100, 0.1, true, false,
                8, 0, 8, Double.NaN, 0.6, true, ms(-600));
        prices.listed.add("XYZ");

        Event event = second(10, 110, listed).getFirst().event();

        assertNull(event.volumeMultiple());
        assertNull(event.venues().getFirst().volumeMultiple());
        assertEquals(at(-600), event.listedAt());
    }

    @Test
    void aPairWhosePriceIsNotInDollarsIsNamedAsAWhole() {
        Instrument source = pair("USDT", "TRY");
        prices.watch("USDT/TRY", source, 35);
        prices.set(source, ms(10), 36.4);

        Event event = second(10, new Detection(source, "USDT/TRY", 10, ms(0), ms(10), 35, 0.04,
                true, false, 13, 0, 13, 2, 0.6, false, -1)).getFirst().event();

        assertEquals("🔺 Unusual buying on USDT/TRY", event.headline());
        assertEquals(4, event.priceChangePct(), 1e-9);
        assertEquals(Level.ALERT, event.level());
        assertEquals("https://www.binance.com/en/trade/USDT_TRY?type=spot",
                event.venues().getFirst().url());
        assertEquals("https://www.tradingview.com/chart/?symbol=BINANCE:USDTTRY",
                event.chartUrl());
    }

    // Rule 2

    @Test
    void theStrongestPairLeads() {
        prices.set(XYZ_BTC, ms(10), 108);
        prices.set(XYZ_TRY, ms(10), 106);

        second(10, move(XYZ_TRY, 10, 0.06, 7), move(XYZ_BTC, 10, 0.08, 9));

        assertEquals("XYZBTC", last().memory().leadSymbol());
        assertEquals(8, lastEvent().priceChangePct(), 1e-9);
    }

    @Test
    void aLiquidDollarPairLeadsBeforeAStrongerOne() {
        prices.set(XYZ_BTC, ms(10), 108);

        second(10, 107, move(XYZ_BTC, 10, 0.08, 9), move(XYZ, 10, 0.07, 7));

        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(7, lastEvent().priceChangePct(), 1e-9);
        assertEquals(9, lastEvent().strength());
    }

    @Test
    void theLeadPassesToALiquidDollarPairDetectedLater() {
        prices.watch("XYZ", XYZ, 102);
        prices.set(XYZ_BTC, ms(10), 110);
        second(10, move(XYZ_BTC, 10, 0.1, 9));
        assertEquals("XYZBTC", last().memory().leadSymbol());
        pass(10, 14);

        second(15, 110.16, move(XYZ, 15, 0.08, 7));

        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(8, lastEvent().priceChangePct(), 1e-9);
        assertEquals(8, lastEvent().peakPriceChangePct(), 1e-9);
        assertEquals(at(0), lastEvent().startedAt());
        assertEquals(List.of("XYZUSDT", "XYZBTC"),
                lastEvent().venues().stream().map(Venue::pair).toList());
    }

    @Test
    void aLeadThatPassesLongAfterTheStartKeepsThePeak() {
        prices.set(XYZ_BTC, ms(10), 110);
        second(10, move(XYZ_BTC, 10, 0.1, 9));
        for (int s = 11; s < 500; s++) {
            second(s, move(XYZ_BTC, s, 0.1, 5));
        }

        second(500, 109, move(XYZ, 500, 0.08, 7));

        assertEquals(9, lastEvent().priceChangePct(), 1e-9);
        assertEquals(10, lastEvent().peakPriceChangePct(), 1e-9);
        assertEquals(Phase.PEAKING, lastEvent().phase());
    }

    // Rule 3

    @Test
    void theStrongestDetectionGivesTheNumbersAndTheHeadline() {
        pump(8);
        prices.buyShare = 0;
        for (int s = 11; s <= 60; s++) {
            second(s, detection(XYZ, s, 30, 0.1, true, false, 7));
        }
        assertEquals("🔺 Unusual buying on XYZ", lastEvent().headline());
        assertEquals(10, lastEvent().windowSeconds());

        second(61, new Detection(XYZ, "XYZ", 60, ms(1), ms(61), 100, 0.1, true, true,
                9, 0, 9, 12, 0, true, -1));

        assertEquals("🔺 Sharp rise on XYZ", lastEvent().headline());
        assertEquals(60, lastEvent().windowSeconds());
        assertEquals(12.0, lastEvent().volumeMultiple());
        assertEquals(9, lastEvent().strength());
    }

    // Rule 4

    @Test
    void anEventBecomesAnAlertAtTheAlertBar() {
        pump(8);
        second(11, 111, move(XYZ, 11, 0.1, 11.9));
        assertEquals(Level.MOVE, lastEvent().level());

        Event alert = second(12, 112, move(XYZ, 12, 0.1, 12)).getFirst().event();
        assertEquals(Level.ALERT, alert.level());
        assertEquals(at(12), alert.alertedAt());

        second(20, 113, move(XYZ, 20, 0.1, 7));
        assertEquals(Level.ALERT, lastEvent().level());
        assertEquals(at(12), lastEvent().alertedAt());
    }

    @Test
    void aFadingEventIsNotPromoted() {
        pump(8);
        second(11, 105);

        second(12, 106, move(XYZ, 12, 0.05, 20));

        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Level.MOVE, lastEvent().level());
        assertNull(lastEvent().alertedAt());
        second(13, 112, move(XYZ, 13, 0.1, 13));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void anotherPairMakesNoAlertIfTheCoinHasALiquidDollarPair() {
        prices.set(XYZ_BTC, ms(10), 110);
        second(10, move(XYZ_BTC, 10, 0.1, 30));
        assertEquals(Level.MOVE, lastEvent().level());

        prices.liquid.remove("XYZ");
        second(11, move(XYZ_BTC, 11, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void aLargeMoveIsAnAlertHoweverSlowlyItCame() {
        pump(8);
        keepAlive(11, 300);
        second(301, 149.9);
        assertEquals(Level.MOVE, lastEvent().level());

        second(302, 150);

        assertEquals(Level.ALERT, lastEvent().level());
        assertEquals(at(302), lastEvent().alertedAt());
    }

    @Test
    void aLargeFallIsAnAlertToo() {
        second(10, 92, from(100, move(XYZ, 10, -0.08, 8)));
        assertEquals(Level.MOVE, lastEvent().level());

        second(20, 50);

        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void aLargeMoveThatFadesOrIsNotInTheLiquidPairIsNoAlert() {
        prices.set(XYZ_BTC, ms(10), 110);
        second(10, move(XYZ_BTC, 10, 0.1, 8));
        prices.set(XYZ_BTC, ms(20), 160);
        second(20);
        assertEquals(Level.MOVE, lastEvent().level());

        prices.set(XYZ_BTC, ms(30), 250);
        second(30);
        prices.set(XYZ_BTC, ms(40), 170);
        prices.liquid.remove("XYZ");
        second(40);
        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Level.MOVE, lastEvent().level());

        prices.set(XYZ_BTC, ms(50), 251);
        second(50);
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void anAlertBySizeCountsForBusyPeriods() {
        for (String coin : List.of("A", "B", "C")) {
            prices.watch(coin, pair(coin, "USDT"), 100);
            prices.set(pair(coin, "USDT"), ms(5), 160);
        }
        second(5, move(pair("A", "USDT"), 5, 0.6, 7), move(pair("B", "USDT"), 5, 0.6, 7),
                move(pair("C", "USDT"), 5, 0.6, 7));
        assertEquals(3, events().stream().filter(e -> e.level() == Level.ALERT).count());

        assertEquals(Level.MOVE, pump(13).level());
    }

    private void onBoth(int second, double price, Detection... detections) {
        bybit.set(ON_BYBIT, ms(second), price);
        second(second, price, detections);
    }

    /** The lead stays on Bybit, though Binance has the liquid pair. */
    @Test
    void aLargeMoveIsAnAlertAfterAnOutageOfTheLead() {
        alsoOnBybit();
        join("XYZ");
        onBoth(10, 110, move(XYZ, 10, 0.1, 8), move(ON_BYBIT, 10, 0.1, 8));
        prices.unknown(XYZ, ms(10), ms(20));
        pass(10, 21);
        onBoth(22, 115);
        pass(22, 29);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());

        onBoth(30, 149, move(XYZ, 30, 0.1, 8));
        assertEquals(Level.MOVE, lastEvent().level());
        onBoth(31, 150);

        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void aLargeMoveIsAnAlertWhileTheLiquidPairIsSilent() {
        alsoOnBybit();
        join("XYZ");
        onBoth(10, 110, move(XYZ, 10, 0.1, 8), move(ON_BYBIT, 10, 0.1, 8));
        for (int s = 11; s <= 40; s++) {
            prices.behind(XYZ, (s - 10) * 1_000);
            bybit.set(ON_BYBIT, ms(s), s < 20 ? 110 : 150);
            second(s);
            // For 15 s it may still be heard of.
            assertEquals(s < 25 ? Level.MOVE : Level.ALERT, lastEvent().level(), "second " + s);
        }
    }

    @Test
    void aLargeMoveThatTheLiquidPairDoesNotFollowIsNoAlert() {
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(10), 110);
        second(10, move(ON_BYBIT, 10, 0.1, 8));
        bybit.set(ON_BYBIT, ms(20), 160);
        second(20);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals(Level.MOVE, lastEvent().level());

        // While nobody can tell, a thin pair does not decide.
        bybit.dayVolumes.put(ON_BYBIT, 200_000.0);
        prices.behind(XYZ, 20_000);
        second(21);
        assertEquals(Level.MOVE, lastEvent().level());
    }

    /** Binance is 14 s behind at the start, and its price of then is soon too long ago. */
    @Test
    void aThinPairAloneIsNoAlertHoweverLongItLasts() {
        alsoOnBybit();
        join("XYZ");
        bybit.dayVolumes.put(ON_BYBIT, 200_000.0);
        prices.behind(XYZ, 14_000);
        bybit.set(ON_BYBIT, ms(10), 160);
        second(10, move(ON_BYBIT, 10, 0.6, 8));
        for (int s = 11; s <= 420; s++) {
            second(s, move(ON_BYBIT, s, 0.02, 1));
        }
        assertEquals(1, events().size());
        assertEquals(Level.MOVE, lastEvent().level());
    }

    /** Its price of 20 s ago says nothing about how far it is from the start now. */
    @Test
    void aLiquidPairThatRunsBehindGetsItsOwnStartPrice() {
        alsoOnBybit();
        join("XYZ");
        prices.behind(XYZ, 20_000);
        for (int s = 1; s <= 50; s++) {
            double price = 100 + Math.max(0, s - 10) * 0.9;
            bybit.set(ON_BYBIT, ms(s), price);
            prices.set(XYZ, ms(s), price);
            second(s, s == 20 ? new Detection[] {detection(ON_BYBIT, 20, 10, 0.09, true, false, 8)}
                    : s == 40 ? new Detection[] {detection(XYZ, 20, 10, 0.09, true, false, 8)}
                    : new Detection[0]);
            assertTrue(events().isEmpty() || Math.abs(last().event().startPrice() - 100) < 1e-6, "second " + s);
        }
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertTrue(lastEvent().priceChangePct() <= 18, lastEvent().priceChangePct() + "%"); // as at 30
    }

    @Test
    void theAlertBarRisesInBusyPeriods() {
        List<Detection> three = new ArrayList<>();
        for (String coin : List.of("A", "B", "C")) {
            prices.watch(coin, pair(coin, "USDT"), 100);
            prices.set(pair(coin, "USDT"), ms(5), 110);
            three.add(move(pair(coin, "USDT"), 5, 0.1, 12));
        }
        second(5, three.toArray(Detection[]::new));
        assertEquals(3, events().stream().filter(e -> e.level() == Level.ALERT).count());

        assertEquals(Level.MOVE, pump(13).level());
        second(11, 111, move(XYZ, 11, 0.1, 13.8));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void anEventHeldBackIsPromotedOnceTheBarIsNormalAgain() {
        List<TrackedEvent> earlier = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            earlier.add(endedAlert(i, -55 * MINUTE));
        }
        book.resume(earlier);
        assertEquals(Level.MOVE, pump(13).level());
        for (int s = 11; s <= 5 * MINUTE + 1; s++) {
            second(s, 110 + s * 0.01, move(XYZ, s, 0.1, 13));
        }

        Event promoted = reports.stream().map(TrackedEvent::event)
                .filter(event -> event.level() == Level.ALERT).findFirst().orElseThrow();
        assertEquals(at(5 * MINUTE), promoted.alertedAt());
    }

    private static TrackedEvent endedAlert(int id, int alerted) {
        Event event = new Event(new UUID(9, id), 5, "OLD" + id, Level.ALERT, Phase.OVER,
                Direction.UP, "h", at(alerted), at(alerted), at(alerted), at(alerted + 300),
                at(alerted + 300), EndReason.QUIET, null, null, 1, 1, null, 10, null, 12,
                List.of(new Venue("binance", "OLDUSDT", 1, null, "u")), null, "u", null, false);
        return new TrackedEvent(event, new EventMemory("OLDUSDT", Map.of("OLDUSDT", 1.0), 1, 0,
                ms(alerted), ms(alerted), EventMemory.NOT_INTERRUPTED, Map.of(), 0, 0,
                EventMemory.NOT_PAST_START, null, null, false, null, null));
    }

    // Rule 5

    @Test
    void anEventPeaksAfterAMinuteWithoutAnExtreme() {
        pump(8);
        keepAlive(10, 69);
        assertEquals(Phase.BUILDING, lastEvent().phase());

        keepAlive(69, 70);
        assertEquals(Phase.PEAKING, lastEvent().phase());
        assertEquals(at(70), lastEvent().updatedAt());

        second(71, 110.5);
        assertEquals(Phase.BUILDING, lastEvent().phase());
    }

    @Test
    void anEventFadesOnceMoreThanAQuarterIsGivenBack() {
        pump(8);
        second(11, 107.6);
        second(12, 107.5);
        assertEquals(Phase.BUILDING, lastEvent().phase());

        assertEquals(Phase.FADING, second(13, 107.4).getFirst().event().phase());
    }

    @Test
    void aFadingEventStaysSoUntilANewExtreme() {
        pump(8);
        second(11, 107.4);
        second(12, 109.9);
        second(14, 110);
        assertEquals(Phase.FADING, lastEvent().phase());

        second(15, 110.1);
        assertEquals(Phase.BUILDING, lastEvent().phase());
    }

    @Test
    void aFallIsJudgedTheOtherWayRound() {
        second(10, 90, move(XYZ, 10, -0.1, 8));
        assertEquals(Direction.DOWN, lastEvent().direction());
        assertEquals("🔻 Sharp drop on XYZ", lastEvent().headline());
        assertEquals(-10, lastEvent().peakPriceChangePct(), 1e-9);

        second(11, 92.4);
        assertEquals(Phase.BUILDING, lastEvent().phase());
        second(12, 92.6);
        assertEquals(Phase.FADING, lastEvent().phase());
        second(13, 89);
        assertEquals(Phase.BUILDING, lastEvent().phase());
    }

    @Test
    void anEventWithVolumeOnlyGoesByVolume() {
        Event event = busyEvent();
        assertEquals(Direction.NONE, event.direction());
        assertEquals("🔹 Unusual volume on XYZ", event.headline());
        assertEquals(Phase.BUILDING, event.phase());

        prices.trades(XYZ, ms(10), 5_000);
        pass(10, 69);
        assertEquals(Phase.BUILDING, lastEvent().phase());
        pass(69, 70);
        assertEquals(Phase.PEAKING, lastEvent().phase());
        prices.trades(XYZ, ms(70), 4_900);
        pass(70, 80);
        assertEquals(Phase.FADING, lastEvent().phase());
        prices.trades(XYZ, ms(80), 11_000);
        pass(80, 90);
        assertEquals(Phase.BUILDING, lastEvent().phase());
    }

    @Test
    void anEventWithVolumeOnlyThatGainsAMoveGoesByPrice() {
        busyEvent();
        prices.trades(XYZ, ms(10), 0);

        second(20, 104, move(XYZ, 20, 0.04, 7));

        assertEquals(1, events().size());
        assertEquals(Direction.UP, lastEvent().direction());
        assertEquals("🔺 Unusual buying on XYZ", lastEvent().headline());
        assertEquals(Phase.BUILDING, lastEvent().phase());
        assertEquals(at(0), lastEvent().startedAt());
        assertEquals(8, lastEvent().strength());
        second(21, 102.9);
        assertEquals(Phase.FADING, lastEvent().phase());
    }

    @Test
    void anEventNeverSaysTheOppositeOfItsPrice() {
        busyEvent();
        second(20, 95);

        second(25, 97, move(XYZ, 25, 0.02, 7));

        assertEquals(Direction.NONE, lastEvent().direction());
    }

    @Test
    void aVolumeEventThatTurnsKnowsHowFarThePriceWent() {
        for (int side : new int[] {1, -1}) {
            for (boolean restarted : new boolean[] {false, true}) {
                book = newBook(1);
                reports.clear();
                second(9, 100);
                second(10, busy(XYZ, 10, 8));
                second(20, 100 + side * 20);
                second(30, 100 + side * 14);
                for (int s = 31; s < 500; s++) {
                    second(s, 100 + side * 16, busy(XYZ, s, 1));
                    if (s == 100 && restarted) {
                        // Reported, so that the memory is from now.
                        second(s, busy(XYZ, s, 9));
                        prices.trades(XYZ, ms(s), 100);
                        pass(s, s + 10);
                        restart();
                        s += 10;
                    }
                }

                second(500, move(XYZ, 500, side * 0.02, 8));

                assertEquals(1, events().size());
                assertEquals(side * 16, lastEvent().priceChangePct(), 1e-9);
                assertEquals(side * 20, lastEvent().peakPriceChangePct(), 1e-9);
                assertEquals(Phase.FADING, lastEvent().phase());
            }
        }
    }

    // Rule 6

    @Test
    void anEventIsOverAfterFiveQuietMinutes() {
        pump(8);
        pass(10, 309);
        assertNull(lastEvent().endedAt());

        Event over = second(310).getFirst().event();

        assertEquals(Phase.OVER, over.phase());
        assertEquals(EndReason.QUIET, over.endReason());
        assertEquals(at(310), over.endedAt());
        int count = reports.size();
        pass(310, 400);
        assertEquals(count, reports.size());
    }

    @Test
    void aWeakDetectionKeepsAnEventFromGoingQuiet() {
        pump(8);
        pass(10, 299);
        second(300, move(XYZ, 300, 0.02, 0.5));
        pass(300, 599);
        assertNull(lastEvent().endedAt());

        second(600);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    // Rule 7

    @Test
    void theSameMoveWithinHalfAnHourReopensTheEvent() {
        Event first = pump(8);
        pass(10, 310);
        pass(310, 310 + 29 * MINUTE);
        int s = 311 + 29 * MINUTE;
        assertTrue(second(s, 112, move(XYZ, s, 0.02, 5.9)).isEmpty());

        Event again = second(s + 1, 113, move(XYZ, s + 1, 0.03, 7)).getFirst().event();

        assertEquals(first.id(), again.id());
        assertEquals(first.startedAt(), again.startedAt());
        assertEquals(Phase.BUILDING, again.phase());
        assertNull(again.endedAt());
        assertNull(again.endReason());
        assertEquals(13, again.priceChangePct(), 1e-9);
    }

    @Test
    void theSameMoveAfterMoreThanHalfAnHourIsANewEvent() {
        pump(8);
        pass(10, 310 + 31 * MINUTE);
        int s = 311 + 31 * MINUTE;

        second(s, 113, move(XYZ, s, 0.03, 7));

        assertEquals(2, events().size());
    }

    @Test
    void volumeReopensOnlyAVolumeEvent() {
        busyEvent();
        pass(10, 310);
        second(400, busy(XYZ, 400, 7));
        assertEquals(1, events().size());
        assertNull(lastEvent().endedAt());

        prices.set(OTHER, ms(410), 110);
        second(410, move(OTHER, 410, 0.1, 8));
        pass(410, 710);
        second(800, busy(OTHER, 800, 7));
        assertEquals(3, events().size());
    }

    // Rule 8

    @Test
    void aMoveTheOtherWayChangesNothingBeforeItIsPastTheStart() {
        pump(8);
        second(12, 104, move(XYZ, 12, -0.05, 60));
        second(14, 99.1, move(XYZ, 14, -0.09, 60));

        assertEquals(1, events().size());
        assertEquals(8, lastEvent().strength());
        assertEquals(Direction.UP, lastEvent().direction());
        assertEquals(Phase.FADING, lastEvent().phase());

        second(15, 99, move(XYZ, 15, -0.09, 60));
        assertEquals(2, events().size());
    }

    @Test
    void fallThroughTheStart() {
        Event up = pump(8);
        second(11, 106);
        second(12, 101, move(XYZ, 12, -0.08, 15));
        second(13, 99.5, move(XYZ, 13, -0.09, 15));
        List<TrackedEvent> changed = second(14, 96, move(XYZ, 14, -0.13, 20));

        assertEquals(2, changed.size());
        Event closed = changed.get(0).event();
        assertEquals(up.id(), closed.id());
        assertEquals(EndReason.OPPOSITE_MOVE, closed.endReason());
        assertEquals(Phase.OVER, closed.phase());
        Event down = changed.get(1).event();
        assertEquals(Direction.DOWN, down.direction());
        assertEquals(-4, down.priceChangePct(), 1e-9);
        assertEquals(at(13), down.startedAt());
        assertEquals(at(14), down.detectedAt());
        assertEquals(Phase.BUILDING, down.phase());
        assertEquals(100.0, changed.get(1).memory().startPrices().get("XYZUSDT"));
        assertEquals(2, events().size());
    }

    @Test
    void aMoveTheOtherWayCountsOnlyBeyondTheStart() {
        for (boolean restarted : new boolean[] {false, true}) {
            book = newBook(1);
            reports.clear();
            pump(8);
            // 4 of the 13% are beyond the start, too few for the page with a strength of 19.
            second(14, 96, move(XYZ, 14, -0.13, 19));
            assertEquals(1, events().size());

            second(15, 96, move(XYZ, 15, -0.13, 26));
            assertEquals(2, events().size());
            assertEquals(Direction.DOWN, lastEvent().direction());
            assertEquals(at(14), lastEvent().startedAt());
            assertEquals(8, lastEvent().strength(), 1e-9);
            assertEquals(Level.MOVE, lastEvent().level());
            if (restarted) {
                restart();
                second(16, 96);
            }

            // It grows as the move goes on.
            second(17, 95, move(XYZ, 17, -0.1, 20));
            assertEquals(10, lastEvent().strength(), 1e-9);
            assertEquals(Level.MOVE, lastEvent().level());
            second(20, 92, move(XYZ, 20, -0.16, 32));
            assertEquals(16, lastEvent().strength(), 1e-9);
            assertEquals(Level.ALERT, lastEvent().level());
        }
    }

    @Test
    void aMoveThatBeganBeyondTheStartCountsInFull() {
        pump(8);
        second(14, 96, move(XYZ, 14, -0.13, 26));
        assertEquals(8, lastEvent().strength(), 1e-9);

        // From 96, where the price has been since 14.
        second(24, 90, move(XYZ, 24, 90 / 96.0 - 1, 11));

        assertEquals(11, lastEvent().strength());
    }

    @Test
    void aWayBackToTheStartNeverCounts() {
        pump(8);
        second(14, 96, move(XYZ, 14, -0.13, 26));
        // Above the start again, so that this window has a way back too, though it began later.
        second(20, 102);

        second(30, 95, move(XYZ, 30, 95 / 102.0 - 1, 14));

        assertEquals(2, events().size());
        // 5 of the 7 that it fell from 102.
        assertEquals(10.2, lastEvent().strength(), 1e-9);
    }

    @Test
    void everyPairCountsFromItsOwnStart() {
        prices.set(XYZ_TRY, ms(0), 200);
        pump(8);
        prices.set(XYZ_TRY, ms(14), 196);
        second(14, 96, move(XYZ, 14, -0.13, 26));
        assertEquals(8, lastEvent().strength(), 1e-9);

        // 10 of the 16% are beyond the 200 at which this pair started.
        prices.set(XYZ_TRY, ms(6), 180 / 0.84);
        prices.set(XYZ_TRY, ms(16), 180);
        second(16, move(XYZ_TRY, 16, -0.16, 32));

        assertEquals(2, events().size());
        assertEquals(20, lastEvent().strength(), 1e-9);
        assertEquals("XYZUSDT", last().memory().leadSymbol());
    }

    @Test
    void theStartOfANewLeadCounts() {
        prices.liquid.remove("XYZ");
        prices.set(XYZ_BTC, ms(0), 200);
        prices.set(XYZ_BTC, ms(10), 220);
        second(10, 110, from(200, move(XYZ_BTC, 10, 0.1, 8)));
        prices.set(XYZ_BTC, ms(4), 192 / 0.87);
        prices.set(XYZ_BTC, ms(14), 192);
        second(14, 96, move(XYZ_BTC, 14, -0.13, 26));
        assertEquals(2, events().size());
        assertEquals("XYZBTC", last().memory().leadSymbol());
        assertEquals(8, lastEvent().strength(), 1e-9);

        prices.liquid.put("XYZ", XYZ);
        prices.set(XYZ, ms(6), 90 / 0.84);
        second(16, 90, move(XYZ, 16, -0.16, 32));
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(-10, lastEvent().priceChangePct(), 1e-9);
        assertEquals(20, lastEvent().strength(), 1e-9);

        prices.set(XYZ, ms(8), 88 / 0.84);
        second(18, 88, move(XYZ, 18, -0.16, 32));
        assertEquals(24, lastEvent().strength(), 1e-9);
    }

    @Test
    void theVolumeOfAMoveTheOtherWayCountsInFull() {
        pump(8);
        // A price score of 13 and a volume score of 10, in a window with the factor 0.8.
        Detection both = move(XYZ, 14, -0.13, 13);
        second(14, 96, new Detection(XYZ, "XYZ", 10, both.startMs(), both.atMs(), 100, -0.13, true,
                true, 13, 10, 0.8 * 18, 8, 0.6, true, -1));

        assertEquals(2, events().size());
        assertEquals(0.8 * (10 + 4 / 2.0), lastEvent().strength(), 1e-9);
    }

    @Test
    void aWeakMoveTheOtherWayOpensNothing() {
        pump(8);
        second(11, 96, move(XYZ, 11, -0.13, 5.9));

        assertEquals(1, events().size());
        assertNull(lastEvent().endedAt());
    }

    @Test
    void theStartHoldsForHalfAnHourAfterTheEvent() {
        pump(8);
        pass(10, 310);
        second(400, 105, move(XYZ, 400, -0.05, 9));
        assertEquals(1, events().size());

        second(500, 99.5);
        second(1_500, 98, move(XYZ, 1_500, -0.02, 9));

        assertEquals(2, events().size());
        assertEquals(EndReason.QUIET, events().get(0).endReason());
        assertEquals(-2, lastEvent().priceChangePct(), 1e-9);
        assertEquals(at(500), lastEvent().startedAt());
    }

    @Test
    void aVolumeEventDoesNotLiftTheRuleForAMoveThatIsOver() {
        pump(8);
        pass(10, 310);
        second(400, busy(XYZ, 400, 8));
        assertEquals(2, events().size());

        second(410, 105, move(XYZ, 410, -0.05, 9));

        assertEquals(Direction.NONE, lastEvent().direction());
        assertEquals(2, events().size());
    }

    @Test
    void anEventThatIsOverDoesNotWaitForAPairThatIsGone() {
        prices.set(XYZ_BTC, ms(10), 110);
        Event first = pump(8);
        pass(10, 310);
        prices.unwatch(XYZ);
        prices.liquid.remove("XYZ");
        prices.set(XYZ_BTC, ms(400), 98);
        pass(310, 399);

        second(400, move(XYZ_BTC, 400, -0.1, 45));

        assertEquals(2, events().size());
        assertEquals(first.id(), events().getFirst().id());
        assertEquals(Direction.DOWN, lastEvent().direction());
        assertEquals(-2, lastEvent().priceChangePct(), 1e-9);
        assertEquals(at(400), lastEvent().startedAt());
    }

    @Test
    void theLeadersNeedASmallerMove() {
        prices.set(BTC, ms(10), 101);
        second(10, move(BTC, 10, 0.01, 8));
        prices.set(BTC, ms(11), 99.6);
        second(11, move(BTC, 11, -0.014, 30));

        assertEquals(2, events().size());
    }

    @Test
    void theNewestMoveDecidesWhichOneGoesOn() {
        for (double price : new double[] {107, 98}) {
            for (boolean restarted : new boolean[] {false, true}) {
                book = newBook(1);
                reports.clear();
                pump(8);
                pass(10, 310);
                second(320, from(110, busy(XYZ, 320, 8)));
                second(330, 115, move(XYZ, 330, 0.04, 8));
                assertEquals(Direction.UP, lastEvent().direction());
                pass(330, 630);
                second(790, 108, move(XYZ, 790, -0.05, 17));
                assertEquals(3, events().size());
                assertEquals(-100 * 2 / 110.0, lastEvent().priceChangePct(), 1e-9);
                pass(790, 1_100);
                assertEquals(EndReason.QUIET, lastEvent().endReason());
                if (restarted) {
                    restart();
                }

                second(1_200, price, move(XYZ, 1_200, -0.02, 8));

                assertEquals(3, events().size());
                assertEquals(new UUID(0, 3), lastEvent().id());
                assertNull(lastEvent().endedAt());
            }
        }
    }

    @Test
    void aMoveAfterLostDataReplacesTheOneBeforeIt() {
        pump(8);
        prices.unknown(XYZ, ms(20), ms(400));
        pass(10, 400);
        assertEquals(EndReason.DATA_LOST, lastEvent().endReason());
        second(410, 113, from(110, move(XYZ, 410, 0.03, 8)));
        second(420, 108, from(113, move(XYZ, 420, -0.04, 16)));
        assertEquals(3, events().size());
        assertEquals(Direction.DOWN, lastEvent().direction());
        pass(420, 720);
        assertEquals(EndReason.QUIET, lastEvent().endReason());

        second(800, 107, move(XYZ, 800, -0.02, 8));

        assertEquals(3, events().size());
        assertNull(lastEvent().endedAt());
    }

    @Test
    void aMoveThatDoesNotTurnAVolumeEventLeavesTheOneBeforeIt() {
        pump(8);
        pass(10, 310);
        second(400, 96);
        second(410, from(96, busy(XYZ, 410, 8)));
        second(420, 98, move(XYZ, 420, -0.02, 8));
        assertEquals(Direction.NONE, lastEvent().direction());
        pass(420, 720);

        second(800, 99.5, move(XYZ, 800, -0.02, 8));

        assertEquals(2, events().size());
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void collapseOnHighVolumeIsFading() {
        pump(8);
        for (int s = 11; s <= 40; s++) {
            second(s, 110 - (s - 10) / 6.0,
                    detection(XYZ, s, 10, -0.03, true, true, 40), busy(XYZ, s, 30));
        }

        assertEquals(1, events().size());
        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Direction.UP, lastEvent().direction());
    }

    // Rule 9

    @Test
    void anUnknownPriceFreezesThePhase() {
        pump(8);
        prices.unknown(XYZ, ms(65), ms(100));
        pass(10, 65);
        int before = reports.size();
        pass(65, 70);
        assertEquals(Phase.PEAKING, lastEvent().phase());
        assertFalse(lastEvent().dataInterrupted());
        assertEquals(before + 1, reports.size());

        Event interrupted = second(71).getFirst().event();
        assertTrue(interrupted.dataInterrupted());
        assertEquals(ms(65), last().memory().interruptedSinceMs());
        prices.set(XYZ, ms(101), 105);
        pass(71, 100);
        assertEquals(before + 2, reports.size());

        Event back = second(101).getFirst().event();
        assertFalse(back.dataInterrupted());
        assertEquals(Phase.FADING, back.phase());
        assertEquals(EventMemory.NOT_INTERRUPTED, last().memory().interruptedSinceMs());
    }

    @Test
    void anInterruptedEventIsClosedAfterFiveMinutes() {
        pump(8);
        prices.unknown(XYZ, ms(20), ms(1_000));
        pass(10, 319);
        assertTrue(lastEvent().dataInterrupted());
        assertNull(lastEvent().endedAt());

        Event lost = second(320).getFirst().event();
        assertEquals(EndReason.DATA_LOST, lost.endReason());
        assertEquals(Phase.OVER, lost.phase());
        assertFalse(lost.dataInterrupted());
    }

    @Test
    void timeWithoutDataIsNotQuietTime() {
        pump(8);
        prices.unknown(XYZ, ms(200), ms(400));
        pass(10, 510);
        assertNull(lastEvent().endedAt());

        pass(510, 511);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void aPairThatIsNoLongerWatchedInterruptsTheEvent() {
        pump(8);
        prices.unwatch(XYZ);
        pass(10, 16);

        assertTrue(lastEvent().dataInterrupted());
    }

    @Test
    void aSlowConnectionStillGivesPhases() {
        prices.behind(XYZ, 8_000);
        for (int s = 1; s <= 10; s++) {
            prices.set(XYZ, ms(s), 100 + s);
        }
        prices.set(XYZ, ms(11), 105);
        pass(0, 17);
        second(18, move(XYZ, 10, 0.1, 8));
        assertEquals(Phase.BUILDING, lastEvent().phase());

        second(19);
        assertEquals(Phase.FADING, lastEvent().phase());
        pass(19, 60);
        assertFalse(lastEvent().dataInterrupted());
    }

    @Test
    void timeNeverGoesBackwards() {
        pump(8);
        second(20, 111);
        prices.set(XYZ, ms(21), 112);
        second(22);
        second(17, move(XYZ, 17, 0.1, 12));
        for (int i = 1; i < reports.size(); i++) {
            assertFalse(reports.get(i).event().updatedAt()
                    .isBefore(reports.get(i - 1).event().updatedAt()));
        }
        assertEquals(at(22), lastEvent().alertedAt());
        assertEquals(12, lastEvent().priceChangePct(), 1e-9);
    }

    @Test
    void aDeadConnectionHoldsUpNoOtherEvent() {
        pump(8);
        prices.set(OTHER, ms(11), 110);
        second(11, move(OTHER, 11, 0.1, 8));
        prices.unknown(XYZ, ms(11), ms(2_000));
        pass(11, 311);

        assertEquals(List.of(EndReason.DATA_LOST, EndReason.QUIET),
                events().stream().map(Event::endReason).toList());
    }

    @Test
    void anInterruptedVolumeEventStaysFrozenWhenItsWindowChanges() {
        busyEvent();
        prices.trades(XYZ, ms(10), 1_000);
        pass(10, 30);
        assertEquals(Phase.FADING, lastEvent().phase());
        prices.unknown(XYZ, ms(30), ms(100));
        prices.liquid.remove("XYZ");
        pass(30, 50);

        second(51, detection(XYZ_BTC, 51, 30, 0, false, true, 9));

        assertEquals(30, lastEvent().windowSeconds());
        assertTrue(lastEvent().dataInterrupted());
        assertEquals(Phase.FADING, lastEvent().phase());
        pass(51, 129);
        assertFalse(lastEvent().dataInterrupted());
        assertEquals(Phase.FADING, lastEvent().phase());
        second(130);
        assertEquals(Phase.BUILDING, lastEvent().phase());
        assertEquals(30_000, last().memory().peakVolume(), 1e-9);
    }

    // Rule 10

    @Test
    void numbersAreReportedEveryTwoSeconds() {
        pump(8);
        assertTrue(second(11, 111).isEmpty());
        assertEquals(12, second(12, 112).getFirst().event().priceChangePct(), 1e-9);
        assertTrue(second(13, 113).isEmpty());
        assertEquals(13, second(14).getFirst().event().priceChangePct(), 1e-9);
    }

    @Test
    void numbersThatLookTheSameAreNotRepeated() {
        pump(8);
        assertTrue(second(12, 110.4).isEmpty());
        assertTrue(second(14, 109.96).isEmpty());
        assertEquals(1, second(16, 110.6).size());
        assertEquals(1, second(18, 109.9).size());
        assertTrue(second(20, 109.92).isEmpty());
    }

    @Test
    void changesOfTheMarketAreReportedAsThePageShowsThem() {
        pump(8);
        prices.set(BTC, ms(12), 100.04);
        prices.set(ETH, ms(12), 105);
        prices.set(OTHER, ms(12), 90.9);
        assertEquals(1, second(12).size());
        prices.set(BTC, ms(14), 100.06);
        assertEquals(1, second(14).size());
        prices.set(ETH, ms(16), 107);
        assertTrue(second(16).isEmpty());
    }

    @Test
    void aPhaseIsReportedAtOnce() {
        pump(8);

        assertEquals(Phase.FADING, second(11, 105).getFirst().event().phase());
        assertEquals(Phase.BUILDING, second(12, 111).getFirst().event().phase());
    }

    @Test
    void quietNumbersAreNotRepeated() {
        pump(8);
        pass(10, 69);

        assertEquals(1, reports.size());
    }

    // Rule 11

    @Test
    void theMarketIsMeasuredSinceTheStart() {
        prices.crypto.clear();
        for (int i = 0; i < 3; i++) {
            Instrument pair = pair("M" + i, "USDT");
            prices.watch("M" + i, pair, 50);
            prices.set(pair, ms(10), 50 * (1.02 + i * 0.01));
            prices.liquid.put("M" + i, pair);
            prices.crypto.add("M" + i);
        }
        prices.set(BTC, ms(10), 101);
        prices.set(ETH, ms(10), 98);
        pump(8);
        Market market = lastEvent().market();
        assertEquals(3, market.medianChangePct(), 1e-9);
        assertEquals(1, market.btcChangePct(), 1e-9);
        assertEquals(-2, market.ethChangePct(), 1e-9);

        // Another set of liquid coins does not change what is compared.
        prices.liquid.keySet().removeIf(coin -> coin.startsWith("M"));
        prices.crypto.removeIf(coin -> coin.startsWith("M"));
        second(12, 120);
        assertEquals(3, lastEvent().market().medianChangePct(), 1e-9);
    }

    // Rule 12

    @Test
    void venuesAreTheDetectedPairs() {
        List<Detection> detections = new ArrayList<>();
        for (String quote : List.of("BNB", "EUR", "FDUSD", "ETH", "BRL")) {
            Instrument pair = pair("XYZ", quote);
            prices.watch("XYZ", pair, 100);
            prices.set(pair, ms(10), 107);
            detections.add(move(pair, 10, 0.07, 6));
        }
        second(10, detections.toArray(Detection[]::new));
        assertEquals(5, lastEvent().venues().size());

        second(12, 109, move(XYZ, 12, 0.09, 7));

        List<Venue> venues = lastEvent().venues();
        assertEquals(5, venues.size());
        assertEquals("XYZUSDT", venues.getFirst().pair());
        assertEquals(9, venues.getFirst().priceChangePct(), 1e-9);
        assertEquals(7, venues.get(1).priceChangePct(), 1e-9);
        assertEquals("binance", venues.get(1).exchange());
    }

    // Resuming

    /** Rises, peaks, fades, goes quiet, reopens, and falls through its start. */
    private Detection[] story(Instrument pair, int s, IntToDoubleFunction price) {
        FakePrices of = pair == ON_BYBIT ? bybit : prices;
        of.set(pair, ms(s), price.applyAsDouble(s));
        of.trades(pair, ms(s), 1_000 + 37 * (s % 50));
        prices.set(BTC, ms(s), 100 + s / 300.0);
        if (s == 10 || s == 40 || s == 600 || s == 850) {
            return new Detection[] {move(pair, s, 0.05, s == 40 ? 13 : 8)};
        }
        if (s == 1_000 || s == 1_005) {
            return new Detection[] {move(pair, s, -0.017, 9)};
        }
        return new Detection[0];
    }

    private static double storyPrice(int s) {
        if (s <= 40) {
            return 100 + s / 4.0;
        }
        return s < 200 ? 110 : s < 590 ? 104 : s < 900 ? 112 : Math.max(94, 112 - (s - 900) / 6.0);
    }

    /** The same reports as without a restart, but quiet time counts from the restart. */
    @Test
    void resumedEventGoesOn() {
        assertGoesOn(XYZ);
    }

    @Test
    void resumedEventLedByBybitGoesOn() {
        bybit.watch("XYZ", ON_BYBIT, 100);
        bybit.liquid.put("XYZ", ON_BYBIT);
        // The largest pair, and Binance has none that is liquid.
        prices.dayVolumes.put(XYZ, 200_000.0);
        prices.liquid.remove("XYZ");
        join("XYZ");
        assertGoesOn(ON_BYBIT);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals("bybit", last().memory().exchange());
    }

    private void assertGoesOn(Instrument pair) {
        List<TrackedEvent> whole = tellStory(pair, 0);
        assertEquals(List.of(EndReason.OPPOSITE_MOVE, EndReason.QUIET),
                events().stream().map(Event::endReason).toList());
        List<Integer> quiet = whole.stream().map(TrackedEvent::event)
                .filter(event -> event.endReason() == EndReason.QUIET)
                .map(event -> secondOf(event)).toList();
        assertEquals(List.of(340, 1_305), quiet);

        Map<Integer, Integer> laterQuiet = Map.of(41, 342, 100, 401, 201, 502, 1_000, 1_305,
                1_005, 1_306, 1_006, 1_307);
        for (int stop : new int[] {10, 41, 100, 201, 341, 500, 600, 950, 1_000, 1_005, 1_006,
                1_306}) {
            String message = "stopped at " + stop;
            List<TrackedEvent> parts = tellStory(pair, stop);
            int end = stop < 340 ? 340 : 1_305;
            int later = laterQuiet.getOrDefault(stop, end);

            Event over = parts.stream().map(TrackedEvent::event)
                    .filter(event -> secondOf(event) == later).findFirst().orElseThrow();
            assertEquals(EndReason.QUIET, over.endReason(), message);
            List<Event> expected = without(whole, end, end);
            List<Event> actual = without(parts, end, later);
            assertEquals(expected.size(), actual.size(), message);
            for (int i = 0; i < expected.size(); i++) {
                assertSameEvent(expected.get(i), actual.get(i), message);
            }
        }
    }

    /** With a restart after this second, if it is not 0. */
    private List<TrackedEvent> tellStory(Instrument pair, int stop) {
        book = newBook(1);
        reports.clear();
        for (int s = 1; s <= 1_400; s++) {
            second(s, story(pair, s, EventBookTest::storyPrice));
            if (s == stop) {
                restart();
            }
        }
        return List.copyOf(reports);
    }

    private static int secondOf(Event event) {
        return (int) ((event.updatedAt().toEpochMilli() - T0) / 1_000);
    }

    /** Without the reports of these seconds. */
    private static List<Event> without(List<TrackedEvent> all, int from, int to) {
        return all.stream().map(TrackedEvent::event)
                .filter(event -> secondOf(event) < from || secondOf(event) > to).toList();
    }

    @Test
    void quietTimeCountsFromTheRestart() {
        pump(8);
        keepAlive(10, 250);
        restart();
        pass(260, 560);
        assertNull(lastEvent().endedAt());

        second(561);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void aFadedEventIsNoAlertAfterARestart() {
        pump(8);
        second(11, 105);
        pass(11, 310);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
        second(320, 109);
        // A new scanner knows nothing of the seconds before it started.
        prices.unknown(XYZ, ms(300), ms(390));
        restart();

        second(400, move(XYZ, 400, 0.04, 13));

        assertNull(lastEvent().endedAt());
        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Level.MOVE, lastEvent().level());
    }

    @Test
    void anEventThatFadedAfterItsEndIsNoAlertAfterARestart() {
        pump(8);
        pass(10, 310);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
        second(320, 105);
        second(330, 109);
        prices.unknown(XYZ, ms(300), ms(390));
        restart();

        second(400, move(XYZ, 400, 0.04, 13));
        assertNull(lastEvent().endedAt());
        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Level.MOVE, lastEvent().level());

        second(401, 111, move(XYZ, 401, 0.04, 13));
        assertEquals(Phase.BUILDING, lastEvent().phase());
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void aVolumeEventThatEndedBeforeARestartFadesWhenItTurns() {
        second(9, 110);
        second(10, busy(XYZ, 10, 8));
        pass(10, 310);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
        second(320, 105);
        second(330, 109);
        prices.unknown(XYZ, ms(300), ms(390));
        restart();

        second(400, detection(XYZ, 400, 10, 0.04, true, true, 13));

        assertEquals(1, events().size());
        assertEquals(Direction.UP, lastEvent().direction());
        assertEquals(Phase.FADING, lastEvent().phase());
        assertEquals(Level.MOVE, lastEvent().level());
    }

    /** A volume event that is over, then a rise that is over, then the first one again. */
    private void reopenTheOlderOfTwo(double price, double change) {
        busyEvent();
        pass(10, 310);
        second(400, 113, from(110, move(XYZ, 400, 0.03, 8)));
        pass(400, 700);
        assertEquals(2, events().size());
        second(800, price, busy(XYZ, 800, 8));
        second(810, move(XYZ, 810, change, 8));
        pass(810, 1_110);
        assertEquals(2, events().size());
        assertEquals(new UUID(0, 1), lastEvent().id());
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void theMoveThatEndedLastDecidesAfterARestart() {
        reopenTheOlderOfTwo(95, -0.05);
        assertEquals(Direction.DOWN, lastEvent().direction());
        restart();

        second(1_200, 94, move(XYZ, 1_200, -0.02, 8));

        assertEquals(2, events().size());
        assertEquals(new UUID(0, 1), lastEvent().id());
        assertNull(lastEvent().endedAt());
    }

    @Test
    void anEventThatReopensIsTheNewest() {
        reopenTheOlderOfTwo(112, 0.02);
        assertEquals(Direction.UP, lastEvent().direction());

        // Past the start of the other one, 110, but not past that of this one, 100.
        second(1_200, 108, move(XYZ, 1_200, -0.03, 8));

        assertEquals(2, events().size());
    }

    @Test
    void whenThePriceCrossedTheStartSurvivesARestart() {
        pump(8);
        second(20, 99.8);
        second(22, 99.5);
        second(24, 99.2);
        assertEquals(at(24), lastEvent().updatedAt());
        restart();

        second(30, 98, move(XYZ, 30, -0.02, 8));

        assertEquals(2, events().size());
        assertEquals(at(20), lastEvent().startedAt());
    }

    @Test
    void theDollarPricesComeWithEachReport() {
        second(10, 108, from(100, move(XYZ, 10, 0.08, 8)));
        assertEquals(100, lastEvent().startPrice());
        assertEquals(108, lastEvent().price());

        second(12, 104);

        assertEquals(100, lastEvent().startPrice());
        assertEquals(104, lastEvent().price());
        assertEquals(4, lastEvent().priceChangePct(), 1e-9);
        assertEquals(8, lastEvent().peakPriceChangePct(), 1e-9);
    }

    @Test
    void anEventStoredWithoutPricesGetsThemAfterARestart() {
        pump(8);
        TrackedEvent stored = last();
        book = newBook(2);
        book.resume(List.of(new TrackedEvent(withoutPrices(stored.event()), stored.memory())));

        second(12, 104);

        assertEquals(100, lastEvent().startPrice());
        assertEquals(104, lastEvent().price());
    }

    private static Event withoutPrices(Event e) {
        return new Event(e.id(), e.revision(), e.coin(), e.level(), e.phase(), e.direction(),
                e.headline(), e.startedAt(), e.detectedAt(), e.alertedAt(), e.updatedAt(),
                e.endedAt(), e.endReason(), null, null, e.priceChangePct(), e.peakPriceChangePct(),
                e.volumeMultiple(), e.windowSeconds(), e.buySharePct(), e.strength(), e.venues(),
                e.market(), e.chartUrl(), e.listedAt(), e.dataInterrupted());
    }

    /** Sums of volumes may differ by the last digit. */
    private static void assertSameEvent(Event expected, Event actual, String message) {
        assertEquals(expected.buySharePct(), actual.buySharePct(), 1e-6, message);
        assertEquals(withoutShare(expected), withoutShare(actual), message);
    }

    private static Event withoutShare(Event e) {
        return new Event(e.id(), e.revision(), e.coin(), e.level(), e.phase(), e.direction(),
                e.headline(), e.startedAt(), e.detectedAt(), e.alertedAt(), e.updatedAt(),
                e.endedAt(), e.endReason(), e.startPrice(), e.price(), e.priceChangePct(), e.peakPriceChangePct(),
                e.volumeMultiple(), e.windowSeconds(), null, e.strength(), e.venues(),
                e.market(), e.chartUrl(), e.listedAt(), e.dataInterrupted());
    }

    @Test
    void aResumedEventIsInterruptedUntilItsPriceIsKnown() {
        pump(8);
        TrackedEvent stored = last();
        book = newBook(2);
        book.resume(List.of(stored));
        prices.unknown(XYZ, ms(10), ms(100));

        Event event = second(80).getFirst().event();
        assertTrue(event.dataInterrupted());
        assertEquals(Phase.BUILDING, event.phase());
        assertEquals(stored.event().venues(), event.venues());
        pass(80, 100);

        Event back = second(101, 109).getFirst().event();
        assertFalse(back.dataInterrupted());
        assertEquals(stored.event().id(), back.id());
        assertEquals(stored.event().startedAt(), back.startedAt());
        assertEquals(Phase.PEAKING, back.phase());
        assertEquals(9, back.priceChangePct(), 1e-9);
    }

    @Test
    void aResumedEventWhosePairIsGoneIsClosed() {
        pump(8);
        TrackedEvent stored = last();
        book = newBook(2);
        book.resume(List.of(stored));
        prices.unwatch(XYZ);
        pass(100, 401);

        assertEquals(EndReason.DATA_LOST, lastEvent().endReason());
        assertEquals(stored.event().chartUrl(), lastEvent().chartUrl());
    }

    @Test
    void anEventThatEndedBeforeTheRestartReopens() {
        pump(8);
        pass(10, 310);
        TrackedEvent stored = last();
        book = newBook(2);
        book.resume(List.of(stored));

        second(700, 105, move(XYZ, 700, -0.05, 9));
        assertEquals(stored, last());
        second(701, 115, move(XYZ, 701, 0.05, 9));

        assertEquals(stored.event().id(), lastEvent().id());
        assertNull(lastEvent().endedAt());
        assertNotEquals(Phase.OVER, lastEvent().phase());
    }

    // A coin on two exchanges

    /** Trades on Bybit as well, a third as much as on Binance, and costs 100 there too. */
    private void alsoOnBybit() {
        bybit.watch("XYZ", ON_BYBIT, 100);
        bybit.liquid.put("XYZ", ON_BYBIT);
        bybit.dayVolumes.put(ON_BYBIT, 300_000.0);
    }

    private void join(String ticker) {
        identity.load(List.of(new CoinLink(ticker, "binance", "bybit", at(0), 100, 100)));
    }

    /** Both list it, and nothing joins the two. */
    private void compare(int second) {
        identity.compare(ms(second), Map.of(new Listing("binance", "XYZ"), new Quote(100, ms(second)),
                new Listing("bybit", "XYZ"), new Quote(40, ms(second))));
    }

    private static DetectionSettings withPageBar(double pageBar) {
        DetectionSettings d = TestSettings.DEFAULT;
        return new DetectionSettings(d.windows(), d.minDayVolumeUsd(), d.minWindowVolumeUsd(),
                d.minWindowTrades(), d.minVolumeMultiple(), d.volumeFloor(), d.volumeFactor(),
                d.confirmSeconds(), pageBar, d.alertBar(), d.alertMove(), d.secondExchangeBonus(),
                d.busyPeriods());
    }

    private Event event(int id) {
        return events().stream().filter(event -> event.id().equals(new UUID(0, id)))
                .findFirst().orElseThrow();
    }

    private long reportsOfMerging() {
        return reports.stream().filter(r -> r.event().endReason() == EndReason.MERGED).count();
    }

    /** Up on Binance from 0, detected at 10, and on Bybit from 10, detected at 20; not joined. */
    private void twoEvents(double strength, double change, double otherStrength) {
        alsoOnBybit();
        prices.set(XYZ, ms(10), 110);
        second(10, move(XYZ, 10, 0.1, strength));
        bybit.set(ON_BYBIT, ms(20), 100 * (1 + change));
        second(20, detection(ON_BYBIT, 20, 10, change, true, false, otherStrength));
        assertEquals(2, events().size());
    }

    // Two exchanges, rule 1

    @Test
    void aJoinedCoinHasOneEventAndOthersHaveTheirOwn() {
        alsoOnBybit();
        second(10, 110, move(XYZ, 10, 0.1, 8), move(ON_BYBIT, 10, 0.1, 7));
        assertEquals(2, events().size());

        book = newBook(1);
        reports.clear();
        join("XYZ");
        second(20, move(XYZ, 20, 0.1, 8), move(ON_BYBIT, 20, 0.1, 7));

        assertEquals(1, events().size());
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(Set.of("XYZUSDT", "XYZBTC", "XYZTRY", "bybit:XYZUSDT"),
                last().memory().startPrices().keySet());
        assertEquals("binance", last().memory().exchange());
        assertEquals("XYZ", last().memory().ticker());
    }

    @Test
    void sameSymbolOnBothExchanges() {
        Instrument other = new Instrument("bybit", "BTCUSDT", "BTC", "USDT");
        bybit.watch("BTC", other, 101);
        bybit.liquid.put("BTC", other);
        join("BTC");
        prices.set(BTC, ms(10), 102);
        bybit.set(other, ms(10), 104.03);

        second(10, move(BTC, 10, 0.02, 8), from(101, move(other, 10, 0.03, 7)));

        List<Venue> venues = lastEvent().venues();
        assertEquals(List.of("binance", "bybit"), venues.stream().map(Venue::exchange).toList());
        assertEquals(List.of("BTCUSDT", "BTCUSDT"), venues.stream().map(Venue::pair).toList());
        assertEquals(2, venues.get(0).priceChangePct(), 1e-9);
        assertEquals(3, venues.get(1).priceChangePct(), 1e-9);
        assertEquals(Links.trade(other), venues.get(1).url());
        assertEquals(2, lastEvent().market().btcChangePct(), 1e-9);
    }

    @Test
    void aMoveTheOtherWayOnTheOtherExchangeEndsTheEvent() {
        alsoOnBybit();
        join("XYZ");
        pump(8);
        bybit.set(ON_BYBIT, ms(14), 96);

        second(14, 96, move(ON_BYBIT, 14, -0.04, 10));

        assertEquals(EndReason.OPPOSITE_MOVE, event(1).endReason());
        assertEquals(Direction.DOWN, event(2).direction());
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
    }

    @Test
    void everyExchangeKeepsAVenue() {
        alsoOnBybit();
        join("XYZ");
        List<Detection> detections = new ArrayList<>();
        for (String quote : List.of("BNB", "EUR", "FDUSD", "ETH", "BRL", "TRY")) {
            Instrument pair = pair("XYZ", quote);
            prices.watch("XYZ", pair, 100);
            detections.add(move(pair, 10, 0.07, 7));
        }
        detections.add(move(ON_BYBIT, 10, 0.07, 6));

        second(10, detections.toArray(Detection[]::new));

        assertEquals(List.of("XYZBNB", "XYZEUR", "XYZFDUSD", "XYZETH", "XYZUSDT"),
                lastEvent().venues().stream().map(Venue::pair).toList());
        assertEquals("bybit", lastEvent().venues().getLast().exchange());
    }

    // Two exchanges, rule 2

    @Test
    void aThousandOfACoin() {
        Instrument thousand = pair("1000CAT", "USDT");
        Instrument cat = new Instrument("bybit", "CATUSDT", "CAT", "USDT");
        prices.watch("1000CAT", thousand, 100);
        prices.liquid.put("1000CAT", thousand);
        bybit.watch("CAT", cat, 0.101);
        bybit.liquid.put("CAT", cat);
        join("CAT");
        prices.set(thousand, ms(10), 110);
        bybit.set(cat, ms(10), 0.1111);
        prices.unknown(thousand, ms(10), ms(100));

        second(10, move(thousand, 10, 0.1, 8));
        assertEquals("CAT", lastEvent().coin());
        assertEquals("🔺 Unusual buying on CAT", lastEvent().headline());
        assertEquals(0.1, lastEvent().startPrice(), 1e-12);
        assertEquals(0.11, lastEvent().price(), 1e-12);

        bybit.set(cat, ms(16), 0.11312);
        pass(10, 16);
        assertEquals("bybit:CATUSDT", last().memory().leadSymbol());
        assertEquals(0.101, lastEvent().startPrice(), 1e-12);
        assertEquals(0.11312, lastEvent().price(), 1e-12);
        assertEquals(12, lastEvent().priceChangePct(), 1e-9);
    }

    @Test
    void theLeadersAreThoseOfTheFirstExchangeThatHasThem() {
        Instrument bitcoin = new Instrument("bybit", "BTCUSDT", "BTC", "USDT");
        Instrument ether = new Instrument("bybit", "ETHUSDT", "ETH", "USDT");
        for (Instrument pair : List.of(bitcoin, ether)) {
            bybit.watch(pair.base(), pair, 100);
            bybit.liquid.put(pair.base(), pair);
            bybit.set(pair, ms(10), 105);
        }
        prices.unwatch(ETH);
        prices.liquid.remove("ETH");
        prices.set(BTC, ms(10), 101);
        pump(8);
        assertEquals(1, lastEvent().market().btcChangePct(), 1e-9);
        assertEquals(5, lastEvent().market().ethChangePct(), 1e-9);
        assertEquals(Set.of("BTC", "ETH", "OTHER"), last().memory().marketAtStart().keySet());

        restart();
        bybit.set(ether, ms(12), 106);
        second(12, 112);
        assertEquals(6, lastEvent().market().ethChangePct(), 1e-9);
    }

    // Two exchanges, rule 3

    @Test
    void theOtherExchangeMakesAMoveStronger() {
        for (int second : new int[] {70, 71}) {
            book = newBook(1, withPageBar(9));
            reports.clear();
            alsoOnBybit();
            join("XYZ");
            second(10, move(ON_BYBIT, 10, 0.05, 6));

            second(second, 110, move(XYZ, second, 0.1, 8));

            assertEquals(second == 70 ? 1 : 0, events().size());
        }
        second(75, move(ON_BYBIT, 75, 0.05, 6), move(XYZ, 75, 0.1, 8));
        assertEquals(9.5, lastEvent().strength(), 1e-9);
    }

    @Test
    void aWeakerOneThatComesLastCountsForItself() {
        alsoOnBybit();
        join("XYZ");
        second(10, 104, move(XYZ, 10, 0.04, 5.9));

        second(20, move(ON_BYBIT, 20, 0.04, 5));
        assertEquals(1, events().size());

        assertEquals(6.25, lastEvent().strength(), 1e-9);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals(at(10), lastEvent().startedAt());
        assertEquals(at(20), lastEvent().detectedAt());
    }

    /** A connection that runs behind delivers the older of the two last. */
    @Test
    void theOlderOneMayComeLast() {
        for (int late : new int[] {20, 19}) {
            book = newBook(1, withPageBar(9));
            reports.clear();
            alsoOnBybit();
            join("XYZ");
            second(80, move(ON_BYBIT, 80, 0.05, 6));
            second(81, move(XYZ, late, 0.1, 8));
            assertEquals(late == 20 ? 1 : 0, events().size());
        }
    }

    @Test
    void aSpikeThatIsGoneMakesNoAlertOfALaterMove() {
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(10), 130);
        second(10, move(ON_BYBIT, 10, 0.3, 30));
        bybit.set(ON_BYBIT, ms(15), 100);
        pass(10, 29);

        second(30, 103, move(XYZ, 30, 0.03, 7));
        second(31, move(XYZ, 31, 0.03, 7));

        assertEquals(1, events().size());
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(Level.MOVE, lastEvent().level());
        assertEquals(30, lastEvent().strength());
    }

    @Test
    void aMoveBeforeOneTheOtherWayDoesNotCountAgain() {
        alsoOnBybit();
        join("XYZ");
        second(10, 110, move(XYZ, 10, 0.1, 11));
        second(30, 96, move(XYZ, 30, -0.13, 26));
        assertEquals(EndReason.OPPOSITE_MOVE, event(1).endReason());
        assertEquals(Direction.DOWN, event(2).direction());
        prices.set(XYZ, ms(32), 103);
        bybit.set(ON_BYBIT, ms(32), 103);
        pass(30, 49);

        second(50, move(ON_BYBIT, 50, 0.03, 4));

        assertEquals(2, events().size());
        assertNull(event(2).endReason());
    }

    @Test
    void aSilentExchangeDoesNotGetTheLeadBack() {
        alsoOnBybit();
        join("XYZ");
        second(10, 110, move(XYZ, 10, 0.1, 11));
        for (int s = 11; s <= 60; s++) {
            // Nobody has noticed that it is silent, so its last price stands.
            prices.behind(XYZ, Math.max(0, s - 12) * 1_000);
            bybit.set(ON_BYBIT, ms(s), 108 + s * 0.1);
            second(s, move(ON_BYBIT, s, 0.08, 7));
        }

        List<String> leads = new ArrayList<>();
        for (TrackedEvent report : reports) {
            String lead = report.memory().leadSymbol();
            if (leads.isEmpty() || !leads.getLast().equals(lead)) {
                leads.add(lead);
            }
        }
        assertEquals(List.of("XYZUSDT", "bybit:XYZUSDT"), leads);
        assertEquals(1, events().size());
        assertFalse(lastEvent().dataInterrupted());
    }

    private static Detection times(double multiple, Detection d) {
        return new Detection(d.pair(), d.coin(), d.windowSeconds(), d.startMs(), d.atMs(),
                d.startPrice(), d.change(), d.price(), d.volume(), d.priceScore(), d.volumeScore(),
                d.strength(), multiple, d.buyShare(), d.dollarPair(), d.listedAtMs());
    }

    @Test
    void theBonusCountsForTheAlertBarToo() {
        alsoOnBybit();
        join("XYZ");
        second(10, 110, move(XYZ, 10, 0.1, 10), move(ON_BYBIT, 10, 0.1, 7.9));
        assertEquals(11.975, lastEvent().strength(), 1e-9);
        assertEquals(Level.MOVE, lastEvent().level());

        second(11, move(XYZ, 11, 0.1, 10), move(ON_BYBIT, 11, 0.1, 8));
        assertEquals(12, lastEvent().strength(), 1e-9);
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void onlyTheSameMoveOfTheSameCoinMakesItStronger() {
        alsoOnBybit();
        second(10, 110, move(XYZ, 10, 0.1, 8), move(ON_BYBIT, 10, 0.1, 6));
        assertEquals(8, event(1).strength());

        book = newBook(1);
        reports.clear();
        join("XYZ");
        // The other way, volume only, and another pair of the same exchange.
        second(20, move(XYZ, 20, 0.1, 8), move(ON_BYBIT, 20, -0.1, 6), busy(ON_BYBIT, 20, 6),
                move(XYZ_BTC, 20, 0.1, 7));
        assertEquals(8, lastEvent().strength());
    }

    // Two exchanges, rule 4

    @Test
    void aMoveOnOneExchangeAloneIsNoAlert() {
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(10), 110);
        second(10, move(ON_BYBIT, 10, 0.1, 30));
        assertEquals(Level.MOVE, lastEvent().level());
        assertEquals(30, lastEvent().strength());

        second(11, 105, move(XYZ, 11, 0.05, 7), move(ON_BYBIT, 11, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level());
        assertEquals(at(11), lastEvent().alertedAt());
    }

    /** Too little may trade there for a detection. */
    @Test
    void aMoveIsNotAloneIfThePriceFollowsOnTheOtherExchange() {
        // The least move that counts within 10 s is 1%.
        assertEquals(Level.ALERT, aloneOnBybit(0.1, 101));
        assertEquals(Level.MOVE, aloneOnBybit(0.1, 100.99));
        assertEquals(Level.MOVE, aloneOnBybit(0.1, 90));
        assertEquals(Level.ALERT, aloneOnBybit(-0.1, 99));
        assertEquals(Level.MOVE, aloneOnBybit(-0.1, 99.01));
        assertEquals(Level.MOVE, aloneOnBybit(-0.1, 110));
    }

    @Test
    void onlyAMoveInTheSameWindowCounts() {
        alsoOnBybit();
        join("XYZ");
        prices.set(XYZ, ms(10), 105);
        bybit.set(ON_BYBIT, ms(20), 110);
        second(20, move(ON_BYBIT, 20, 0.1, 30));
        assertEquals(Level.MOVE, lastEvent().level());
    }

    /** Its last whole window counts, not what is left of it. */
    @Test
    void theOtherExchangeMayBeBehind() {
        alsoOnBybit();
        join("XYZ");
        prices.set(XYZ, ms(10), 101);
        prices.behind(XYZ, 10_000);
        bybit.set(ON_BYBIT, ms(20), 110);
        second(20, move(ON_BYBIT, 20, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    /** What happened there after the detection's window does not count. */
    @Test
    void theOtherExchangeMayBeAhead() {
        assertEquals(Level.ALERT, whileBybitIsBehind(101, 100));
        assertEquals(Level.MOVE, whileBybitIsBehind(100, 101));
    }

    /** Binance at 10, when Bybit's window ends, and at 20, which is now. */
    private Level whileBybitIsBehind(double then, double now) {
        book = newBook(1);
        reports.clear();
        alsoOnBybit();
        join("XYZ");
        prices.set(XYZ, ms(10), then);
        bybit.set(ON_BYBIT, ms(10), 110);
        bybit.behind(ON_BYBIT, 10_000);
        second(20, now, move(ON_BYBIT, 10, 0.1, 30));
        return lastEvent().level();
    }

    /** Nobody can tell whether the price moved there. */
    @Test
    void aMoveIsNotAloneIfThePriceBeforeIsUnknownOnTheOtherExchange() {
        alsoOnBybit();
        join("XYZ");
        prices.unknown(XYZ, ms(9), ms(10));
        bybit.set(ON_BYBIT, ms(20), 110);
        second(20, move(ON_BYBIT, 20, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void aMoveIsNotAloneIfThePriceAtItsEndIsUnknownOnTheOtherExchange() {
        alsoOnBybit();
        join("XYZ");
        prices.unknown(XYZ, ms(0), ms(10));
        bybit.set(ON_BYBIT, ms(10), 110);
        bybit.behind(ON_BYBIT, 10_000);
        second(20, move(ON_BYBIT, 10, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level());
    }

    @Test
    void afterAnOutageAMoveIsAloneOnlyOnceTheWholeWindowIsKnown() {
        assertEquals(Level.ALERT, onBinanceAfterAnOutageOfBybit(30));
        assertEquals(Level.ALERT, onBinanceAfterAnOutageOfBybit(60));
        assertEquals(Level.MOVE, onBinanceAfterAnOutageOfBybit(61));
    }

    /** What a move within 60 s becomes, so long after Bybit is back, where the price stands still. */
    private Level onBinanceAfterAnOutageOfBybit(int seconds) {
        book = newBook(1);
        reports.clear();
        alsoOnBybit();
        join("XYZ");
        bybit.unknown(ON_BYBIT, ms(0), ms(100));
        int now = 100 + seconds;
        second(now, 110, detection(XYZ, now, 60, 0.1, true, false, 30));
        return lastEvent().level();
    }

    /** What an event becomes that only Bybit detects, while Binance's price goes from 100 to this. */
    private Level aloneOnBybit(double change, double price) {
        book = newBook(1);
        reports.clear();
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(10), 100 * (1 + change));
        second(10, price, move(ON_BYBIT, 10, change, 30));
        assertEquals(1, events().size());
        return lastEvent().level();
    }

    @Test
    void aMoveIsNotAloneWhereTheOtherExchangeSaysNothing() {
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(10), 110);

        prices.dayVolumes.put(XYZ, 200_000.0);
        assertAlertOnBybit("not liquid there");
        prices.dayVolumes.clear();
        prices.behind(XYZ, 20_000);
        assertAlertOnBybit("silent, but nobody has noticed");
        prices.behind(XYZ, 0);
        prices.notReady.add(XYZ);
        assertAlertOnBybit("not evaluated");
        prices.notReady.clear();
        prices.blind.add(XYZ);
        assertAlertOnBybit("nothing would be found there");
        prices.blind.clear();
        prices.unknown(XYZ, ms(0), ms(10));
        assertAlertOnBybit("unknown");
    }

    private void assertAlertOnBybit(String why) {
        book = newBook(1);
        reports.clear();
        second(10, move(ON_BYBIT, 10, 0.1, 30));
        assertEquals(Level.ALERT, lastEvent().level(), why);
    }

    @Test
    void volumeOnOneExchangeAloneMayBeAnAlert() {
        alsoOnBybit();
        join("XYZ");

        second(10, busy(XYZ, 10, 13));

        assertEquals(Level.ALERT, lastEvent().level());
    }

    // Two exchanges, rule 5

    /** From 100 to 110 on Bybit and to 109.8 on Binance, detected on Bybit at 10. */
    private void pumpOnBybit() {
        alsoOnBybit();
        join("XYZ");
        bybit.set(ON_BYBIT, ms(0), 102);
        for (int s = 1; s <= 10; s++) {
            prices.set(XYZ, ms(s), 100 + 0.98 * s);
            bybit.set(ON_BYBIT, ms(s), 102 * (1 + 0.01 * s));
        }
        pass(0, 9);
        second(10, from(102, move(ON_BYBIT, 10, 0.1, 8)));
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals(10, lastEvent().priceChangePct(), 1e-9);
    }

    @Test
    void leadPassesWithoutAJump() {
        pumpOnBybit();
        bybit.unknown(ON_BYBIT, ms(10), ms(1_000));
        pass(10, 15);
        assertEquals(1, reports.size());

        Event event = second(16).getFirst().event();

        assertEquals(9.8, event.priceChangePct(), 1e-9);
        assertEquals(100, event.startPrice());
        assertEquals(109.8, event.price(), 1e-9);
        assertEquals(Links.chart(XYZ), event.chartUrl());
        assertEquals(List.of("binance", "bybit"),
                event.venues().stream().map(Venue::exchange).toList());
        assertEquals(9.8, event.venues().getFirst().priceChangePct(), 1e-9);
        pass(16, 309);
        assertTrue(reports.stream().noneMatch(report -> report.event().dataInterrupted()));
        second(310);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void theLeadPassesLongAfterTheStart() {
        pumpOnBybit();
        for (int s = 11; s <= 500; s++) {
            second(s, move(ON_BYBIT, s, 0.02, 1));
        }
        bybit.unknown(ON_BYBIT, ms(500), ms(1_000));
        pass(500, 506);

        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(9.8, lastEvent().priceChangePct(), 1e-9);
        assertEquals(10, lastEvent().peakPriceChangePct(), 1e-9);
        assertFalse(lastEvent().dataInterrupted());
    }

    @Test
    void anEventIsInterruptedOnlyIfNoExchangeDelivers() {
        pumpOnBybit();
        prices.unknown(XYZ, ms(10), ms(100));
        bybit.unknown(ON_BYBIT, ms(10), ms(1_000));
        pass(10, 16);
        assertTrue(lastEvent().dataInterrupted());
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());

        pass(16, 101);
        assertFalse(lastEvent().dataInterrupted());
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        // The time without data is not quiet time: 10 + 300 + 91.
        pass(101, 400);
        assertNull(lastEvent().endedAt());
        second(401);
        assertEquals(EndReason.QUIET, lastEvent().endReason());
    }

    @Test
    void anEventIsClosedIfBothExchangesStaySilent() {
        pumpOnBybit();
        bybit.unknown(ON_BYBIT, ms(10), ms(1_000));
        prices.unknown(XYZ, ms(10), ms(1_000));
        pass(10, 309);
        assertNull(lastEvent().endedAt());

        second(310);
        assertEquals(EndReason.DATA_LOST, lastEvent().endReason());
    }

    /** Before anybody notices that an exchange is silent, its last price stands. */
    @Test
    void twoSilentExchangesDoNotTakeTurns() {
        pumpOnBybit();
        for (int s = 11; s <= 310; s++) {
            bybit.behind(ON_BYBIT, (s - 10) * 1_000);
            prices.behind(XYZ, (s - 9) * 1_000);
            second(s);
            assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
            assertEquals(s >= 16 && s < 310, lastEvent().dataInterrupted());
        }
        assertEquals(EndReason.DATA_LOST, lastEvent().endReason());
    }

    @Test
    void theLeadDoesNotPassToAPairThatIsNotLiquid() {
        pumpOnBybit();
        prices.dayVolumes.put(XYZ, 200_000.0);
        bybit.unknown(ON_BYBIT, ms(10), ms(1_000));
        pass(10, 16);

        assertTrue(lastEvent().dataInterrupted());
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
    }

    @Test
    void theOtherExchangeLeadsUntilTheLargestPairIsDetected() {
        alsoOnBybit();
        join("XYZ");
        prices.set(XYZ_BTC, ms(10), 110);
        prices.set(XYZ, ms(10), 107);
        bybit.set(ON_BYBIT, ms(10), 109);
        second(10, move(XYZ_BTC, 10, 0.1, 8));
        prices.unknown(XYZ_BTC, ms(10), ms(1_000));
        pass(10, 15);

        // Binance's own dollar pair is larger, but only a detection makes it lead.
        second(16);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        second(18, move(XYZ, 18, 0.07, 7));
        assertEquals("XYZUSDT", last().memory().leadSymbol());
        assertEquals(7, lastEvent().priceChangePct(), 1e-9);
    }

    // Two exchanges, rule 6

    @Test
    void theOlderEventGoesOnOnceJoined() {
        twoEvents(8, 0.12, 9);
        join("XYZ");

        List<TrackedEvent> changed = second(21);

        assertEquals(2, changed.size());
        Event merged = event(2);
        assertEquals(EndReason.MERGED, merged.endReason());
        assertEquals(Phase.OVER, merged.phase());
        assertEquals(at(21), merged.endedAt());
        Event older = event(1);
        assertNull(older.endReason());
        assertEquals(at(0), older.startedAt());
        assertEquals(9, older.strength());
        assertEquals(List.of("binance", "bybit"),
                older.venues().stream().map(Venue::exchange).toList());
        assertEquals(12, older.venues().get(1).priceChangePct(), 1e-9);
        assertEquals(100.0, changed.getFirst().memory().startPrices().get("bybit:XYZUSDT"));
        assertEquals(1, book.openEvents());

        pass(21, 500);
        assertEquals(1, reportsOfMerging());
        // The detection of the other one kept it from going quiet.
        assertEquals(at(320), event(1).endedAt());
    }

    @Test
    void theOlderOneTakesOverNumbersOnlyWithAHigherStrength() {
        for (double younger : new double[] {8, 10}) {
            identity = newIdentity();
            all = allPrices();
            book = newBook(1);
            reports.clear();
            alsoOnBybit();
            second(10, 110, move(XYZ, 10, 0.1, 9));
            bybit.set(ON_BYBIT, ms(40), 112);
            second(40, times(12, detection(ON_BYBIT, 40, 30, 0.12, true, false, younger)));
            join("XYZ");
            second(41);

            boolean stronger = younger > 9;
            assertEquals(EndReason.MERGED, event(2).endReason());
            assertEquals(stronger ? 10 : 9, event(1).strength());
            assertEquals(stronger ? 30 : 10, event(1).windowSeconds());
            assertEquals(stronger ? 12.0 : 8.0, event(1).volumeMultiple());
        }
    }

    /**
     * Both pairs rise from 100 at 0 to 110 at 10. The event on Binance starts at 0, and the one on
     * Bybit when the price was 105 already. Then they are joined.
     */
    private void joinedAt(int second, Instrument lead) {
        identity = newIdentity();
        all = allPrices();
        book = newBook(1);
        reports.clear();
        alsoOnBybit();
        for (int s = 1; s <= 10; s++) {
            prices.set(lead, ms(s), 100 + s);
            bybit.set(ON_BYBIT, ms(s), 100 + s);
        }
        second(10, move(lead, 10, 0.1, 8));
        for (int s = 11; s < second - 1; s++) {
            second(s, move(lead, s, 0.02, 1));
        }
        second(second - 1, from(105, move(ON_BYBIT, second - 1, 0.04, 7)));
        assertEquals(2, events().size());
        join("XYZ");
        second(second);
        assertEquals(EndReason.MERGED, event(2).endReason());
        assertEquals(10, event(1).venues().get(1).priceChangePct(), 1e-9);
    }

    private void assertLedByBybitWithoutAJump(int second) {
        Event event = event(1);
        assertEquals("bybit:XYZUSDT", last().memory().leadSymbol());
        assertEquals(10, event.priceChangePct(), 1e-9);
        assertEquals(10, event.peakPriceChangePct(), 1e-9);
        assertEquals(100, event.startPrice(), 1e-9);
        assertEquals(110, event.price(), 1e-9);
        assertEquals(at(0), event.startedAt());
        assertEquals(second < 70 ? Phase.BUILDING : Phase.PEAKING, event.phase());
    }

    @Test
    void theLeadPassesWithoutAJumpAfterAMerge() {
        // Joined and silent within 6 minutes of the start, only joined within them, and neither.
        for (int[] times : new int[][] {{20, 20}, {20, 400}, {400, 400}}) {
            joinedAt(times[0], XYZ);
            for (int s = times[0] + 1; s <= times[1]; s++) {
                second(s, move(XYZ, s, 0.02, 1));
            }
            prices.unknown(XYZ, ms(times[1]), ms(times[1] + 10));
            pass(times[1], times[1] + 6);
            assertLedByBybitWithoutAJump(times[1] + 6);
        }
    }

    @Test
    void aDetectionOnTheLiquidPairAfterAMergeLeadsWithoutAJump() {
        prices.liquid.remove("XYZ");
        prices.unwatch(XYZ);
        for (int second : new int[] {20, 400}) {
            joinedAt(second, XYZ_BTC);
            assertEquals("XYZBTC", reports.stream().filter(r -> r.event().endReason() == null)
                    .toList().getLast().memory().leadSymbol());
            second(second + 2, times(9, move(ON_BYBIT, second + 2, 0.02, 9)));
            assertLedByBybitWithoutAJump(second + 2);
        }
    }

    @Test
    void aMergedPairWithoutAPriceNowCountsFromTheSameStart() {
        for (boolean isKnownAtStart : new boolean[] {true, false}) {
            identity = newIdentity();
            all = allPrices();
            book = newBook(1);
            reports.clear();
            alsoOnBybit();
            bybit.set(ON_BYBIT, ms(5), 105);
            bybit.set(ON_BYBIT, ms(10), 110);
            second(10, 110, move(XYZ, 10, 0.1, 8));
            second(15, from(105, move(ON_BYBIT, 15, 0.04, 7)));
            bybit.unknown(ON_BYBIT, ms(15), ms(30));
            if (!isKnownAtStart) {
                bybit.unknown(ON_BYBIT, ms(-1), ms(0));
            }
            join("XYZ");
            second(16);

            // Without any price there is only its own start.
            assertEquals(isKnownAtStart ? 100.0 : 105.0,
                    reports.stream().filter(r -> r.event().endReason() == null).toList().getLast()
                            .memory().startPrices().get("bybit:XYZUSDT"));
            assertEquals(isKnownAtStart ? 10 : 100 * 5 / 105.0,
                    event(1).venues().get(1).priceChangePct(), 1e-9);
        }
    }

    @Test
    void mergedAlertStaysAnAlert() {
        for (boolean both : new boolean[] {false, true}) {
            identity = newIdentity();
            all = allPrices();
            book = newBook(1);
            reports.clear();
            twoEvents(both ? 13 : 8, 0.12, 14);
            assertEquals(both ? Level.ALERT : Level.MOVE, event(1).level());
            join("XYZ");
            second(21);

            assertEquals(Level.ALERT, event(1).level());
            assertEquals(at(both ? 10 : 20), event(1).alertedAt());
        }
    }

    @Test
    void mergedInOppositeDirections() {
        twoEvents(8, -0.12, 14);
        join("XYZ");
        second(21);

        assertEquals(EndReason.MERGED, event(2).endReason());
        assertEquals(8, event(1).strength());
        assertEquals(Level.MOVE, event(1).level());
        assertEquals(Direction.UP, event(1).direction());
        assertEquals(1, event(1).venues().size());
    }

    @Test
    void aVolumeEventTakesInAMove() {
        alsoOnBybit();
        prices.set(XYZ, ms(15), 105);
        second(10, busy(XYZ, 10, 8));
        bybit.set(ON_BYBIT, ms(20), 107);
        second(20, move(ON_BYBIT, 20, 0.07, 7));
        join("XYZ");
        second(21);

        assertEquals(Direction.UP, event(1).direction());
        assertEquals("🔺 Unusual buying on XYZ", event(1).headline());
        assertEquals(8, event(1).strength());
    }

    @Test
    void anEventThatIsOverStaysAsItEnded() {
        alsoOnBybit();
        pump(8);
        pass(10, 310);
        bybit.set(ON_BYBIT, ms(320), 110);
        second(320, move(ON_BYBIT, 320, 0.1, 8));
        join("XYZ");
        pass(320, 340);

        assertEquals(EndReason.QUIET, event(1).endReason());
        assertNull(event(2).endReason());
        assertEquals(0, reportsOfMerging());
    }

    @Test
    void resumedEventsAreMergedOnce() {
        twoEvents(8, 0.12, 14);
        // Joined just before the restart, which came before the next second.
        join("XYZ");
        restart();
        second(22);
        assertEquals(EndReason.MERGED, event(2).endReason());
        assertEquals(Level.ALERT, event(1).level());
        assertEquals(at(20), event(1).alertedAt());

        restart();
        pass(22, 400);
        assertEquals(1, reportsOfMerging());
        assertEquals(EndReason.QUIET, event(1).endReason());
    }

    @Test
    void aMergedAlertCountsOnceAfterARestart() {
        prices.set(OTHER, ms(5), 110);
        second(5, move(OTHER, 5, 0.1, 12));
        twoEventsAfterAnother();
        join("XYZ");
        second(21);
        restart();
        prices.set(BTC, ms(30), 110);

        // The third alert, for which the bar is still the normal one.
        second(30, move(BTC, 30, 0.1, 12));

        assertEquals(Level.ALERT, lastEvent().level());
    }

    private void twoEventsAfterAnother() {
        alsoOnBybit();
        prices.set(XYZ, ms(10), 110);
        second(10, move(XYZ, 10, 0.1, 8));
        bybit.set(ON_BYBIT, ms(20), 112);
        second(20, move(ON_BYBIT, 20, 0.12, 14));
    }

    // Two exchanges, rule 7

    @Test
    void theNameFollowsTheIdentity() {
        alsoOnBybit();
        compare(0);
        second(10, 110, move(XYZ, 10, 0.1, 8));
        assertEquals("XYZ (Binance)", lastEvent().coin());
        assertEquals("🔺 Unusual buying on XYZ (Binance)", lastEvent().headline());
        assertTrue(second(11).isEmpty());

        join("XYZ");
        Event renamed = second(12).getFirst().event();

        assertEquals("XYZ", renamed.coin());
        assertEquals("🔺 Unusual buying on XYZ", renamed.headline());
    }

    @Test
    void anEventThatIsOverKeepsItsNameUntilItReopens() {
        alsoOnBybit();
        compare(0);
        pump(8);
        pass(10, 310);
        int count = reports.size();
        join("XYZ");
        pass(310, 320);
        assertEquals(count, reports.size());

        second(330, 113, move(XYZ, 330, 0.03, 7));
        assertEquals("XYZ", lastEvent().coin());
        assertEquals(new UUID(0, 1), lastEvent().id());
    }

    // Two exchanges, rule 8

    @Test
    void aCoinThatIsOldOnTheOtherExchangeIsNoNewListing() {
        alsoOnBybit();
        bybit.listed.add("XYZ");
        compare(0);
        bybit.set(ON_BYBIT, ms(10), 110);
        Detection d = move(ON_BYBIT, 10, 0.1, 8);
        second(10, new Detection(ON_BYBIT, "XYZ", 10, d.startMs(), d.atMs(), 100, 0.1, true, false,
                8, 0, 8, Double.NaN, 0.6, true, ms(-600)));
        assertEquals("XYZ (Bybit)", lastEvent().coin());
        assertEquals(at(-600), lastEvent().listedAt());

        join("XYZ");
        second(11);

        assertEquals("XYZ", lastEvent().coin());
        assertNull(lastEvent().listedAt());
    }
}

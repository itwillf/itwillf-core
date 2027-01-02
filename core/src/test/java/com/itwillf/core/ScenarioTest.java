package com.itwillf.core;

import static com.itwillf.core.TestExchange.BINANCE;
import static com.itwillf.core.TestExchange.BTC;
import static com.itwillf.core.TestExchange.BYBIT;
import static com.itwillf.core.TestExchange.COIN;
import static com.itwillf.core.TestExchange.ETH;
import static com.itwillf.core.TestExchange.ON_BYBIT;
import static com.itwillf.core.TestExchange.VOLUME;
import static com.itwillf.core.TestExchange.WBTC;
import static com.itwillf.core.TestExchange.coin;
import static com.itwillf.core.TestExchange.onBybit;
import static com.itwillf.core.event.Direction.DOWN;
import static com.itwillf.core.event.Direction.NONE;
import static com.itwillf.core.event.Direction.UP;
import static com.itwillf.core.event.EndReason.DATA_LOST;
import static com.itwillf.core.event.EndReason.MERGED;
import static com.itwillf.core.event.EndReason.OPPOSITE_MOVE;
import static com.itwillf.core.event.EndReason.QUIET;
import static com.itwillf.core.event.Level.ALERT;
import static com.itwillf.core.event.Level.MOVE;
import static com.itwillf.core.event.Phase.BUILDING;
import static com.itwillf.core.event.Phase.FADING;
import static com.itwillf.core.event.Phase.PEAKING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.TestExchange.Story;
import com.itwillf.core.detect.Trading;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.event.Venue;
import com.itwillf.core.market.Instrument;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The scenarios of intent/spec.md, section 12: trades in, events out. */
class ScenarioTest {

    /** Long enough for every event to be over. */
    private static final int UNTIL_OVER = 1_200;

    private final TestExchange exchange = new TestExchange();
    private final Trading trading = exchange.trading;

    @Test
    void pump() {
        exchange.open();
        Instant before = now();
        pump(exchange, COIN);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        Event event = exchange.onlyEvent();
        assertEquals(10, event.peakPriceChangePct(), 0.7);
        assertEquals(9, event.priceChangePct(), 1);
        assertTrue(event.detectedAt().isBefore(before.plusSeconds(15)), () -> "" + event);
        assertTrue(Duration.between(before, event.startedAt()).abs().toSeconds() <= 10,
                () -> "" + event);
        assertEquals(0, event.market().medianChangePct(), 0.5);
        assertNull(event.listedAt());
    }

    @Test
    void drop() {
        exchange.open();
        trading.move(COIN, -0.1, 60);
        trading.volume(COIN, 15, 60);
        exchange.run(60);
        trading.move(COIN, 0.01, 30);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", DOWN, ALERT, PEAKING, QUIET)), exchange.stories());
        assertEquals(-10, exchange.onlyEvent().peakPriceChangePct(), 0.7);
    }

    @Test
    void volumeWithoutPrice() {
        exchange.open();
        trading.volume(COIN, 100, 120);
        exchange.run(UNTIL_OVER);

        // Volume counts by its logarithm, so without a price move it takes a lot for an alert.
        assertEquals(List.of(new Story("C7", NONE, MOVE, FADING, QUIET)), exchange.stories());
        assertEquals(100, exchange.onlyEvent().volumeMultiple(), 25);
    }

    @Test
    void strayPrint() {
        exchange.open();
        trading.print(COIN, 0.1);
        exchange.run(400);
        trading.print(COIN, -0.1);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(), exchange.stories());
    }

    @Test
    void pumpThatCollapsesOnHighVolume() {
        exchange.open();
        trading.move(COIN, 0.15, 60);
        trading.volume(COIN, 15, 60);
        exchange.run(60);
        // Two thirds of it, on more volume than on the way up.
        trading.move(COIN, 1.05 / 1.15 - 1, 60);
        trading.volume(COIN, 40, 60);
        exchange.run(60);

        assertEquals(FADING, exchange.onlyEvent().phase());
        List<Phase> phases = exchange.reports.stream().map(r -> r.event().phase()).toList();
        assertFalse(phases.subList(phases.indexOf(FADING), phases.size()).contains(BUILDING),
                () -> "" + phases);

        exchange.run(UNTIL_OVER);
        assertEquals(List.of(new Story("C7", UP, ALERT, FADING, QUIET)), exchange.stories());
    }

    @Test
    void pumpThatFallsThroughItsStart() {
        exchange.open();
        trading.move(COIN, 0.1, 60);
        trading.volume(COIN, 15, 60);
        exchange.run(60);
        trading.move(COIN, 0.9 / 1.1 - 1, 60);
        trading.volume(COIN, 15, 60);
        exchange.run(60);
        trading.move(COIN, 0.01, 30);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, FADING, OPPOSITE_MOVE),
                new Story("C7", DOWN, ALERT, PEAKING, QUIET)), exchange.stories());
    }

    @Test
    void feedThatIsSteadilyDelayed() {
        exchange.open();
        pump(exchange, COIN);
        exchange.run(UNTIL_OVER);
        TestExchange late = new TestExchange().delayed(0, 3_000).open();
        pump(late, COIN);
        late.run(UNTIL_OVER);

        // The same trades, so the same events, and no volume is lost.
        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), late.stories());
        assertEquals(exchange.reports, late.reports);
        assertEquals(0, late.bars.lateTrades());
        assertEquals(0, late.unknownSeconds());
    }

    @Test
    void wholeMarketFalls() {
        exchange.open();
        trading.pairs().forEach(pair -> {
            trading.move(pair, -0.08, 300);
            trading.volume(pair, 6, 300);
        });
        exchange.run(300);
        trading.pairs().forEach(pair -> trading.move(pair, 0.01, 60));
        exchange.run(UNTIL_OVER);

        assertEquals(Set.of(new Story("BTC", DOWN, ALERT, PEAKING, QUIET),
                new Story("ETH", DOWN, ALERT, PEAKING, QUIET)), Set.copyOf(exchange.stories()));
        assertEquals(2, exchange.stories().size());
    }

    @Test
    void disconnectAndReconnect() {
        exchange.onConnection(1, coins(1, 30)).open();
        exchange.disconnect(1);
        // Nobody sees these prices change.
        trading.move(COIN, 0.1, 30);
        trading.move(coin(8), -0.1, 30);
        exchange.run(40);
        exchange.reconnect(1);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(), exchange.stories());
        assertTrue(exchange.unknownSeconds() >= 40 * 30);

        pump(exchange, COIN);
        exchange.run(UNTIL_OVER);
        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), exchange.stories());
    }

    @Test
    void newListingThatJumps() {
        exchange.open();
        Instant listed = now();
        Instrument fresh = Trading.pair("NEW", "USDT");
        exchange.list(fresh, 1, VOLUME / 2);
        trading.silent(fresh, 15);
        exchange.run(15);
        // It opens with a jump and most of its volume. Only a window from before its first trade
        // holds both, and such a window does not count.
        trading.move(fresh, 0.028, 4);
        trading.volume(fresh, 1_000, 1);
        exchange.run(400);
        assertEquals(List.of(), exchange.stories());

        pump(exchange, fresh);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("NEW", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        Event event = exchange.onlyEvent();
        assertEquals(listed, event.listedAt());
        assertNull(event.volumeMultiple());
    }

    @Test
    void wrappedCoinFollowsItsCoin() {
        exchange.open();
        fallAndSettle(BTC, WBTC);

        assertEquals(List.of(new Story("BTC", DOWN, ALERT, PEAKING, QUIET)), exchange.stories());
    }

    @Test
    void wrappedCoinBreaksAwayFromItsCoin() {
        exchange.open();
        fallAndSettle(WBTC);

        assertEquals(List.of(new Story("WBTC", DOWN, ALERT, PEAKING, QUIET)), exchange.stories());
    }

    @Test
    void twoConnections() {
        exchange.onConnection(1, coins(31, 60)).delayed(1, 4_000).open();
        pump(exchange, COIN);
        exchange.run(120);
        pump(exchange, coin(40));
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET),
                new Story("C40", UP, ALERT, PEAKING, QUIET)), exchange.stories());
    }

    @Test
    void scannerRestartsDuringAPump() {
        exchange.open();
        trading.move(COIN, 0.1, 60);
        trading.volume(COIN, 15, 60);
        exchange.run(30);
        Event before = exchange.onlyEvent();
        exchange.restartScanner();
        exchange.run(30);
        trading.move(COIN, -0.01, 30);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        Event after = exchange.onlyEvent();
        assertEquals(before.id(), after.id());
        assertEquals(before.startedAt(), after.startedAt());
        assertEquals(10, after.peakPriceChangePct(), 0.7);
    }

    /**
     * An order that is only different in another JVM, such as that of Set.copyOf, is not noticed
     * here. DetectorTest.theOrderInWhichPairsAreFirstSeenChangesNothing covers that.
     */
    @Test
    void sameInputSameEvents() {
        TestExchange again = new TestExchange();
        for (TestExchange each : List.of(exchange, again)) {
            each.onConnection(1, coins(31, 60)).open();
            pump(each, COIN);
            pump(each, coin(40));
            each.trading.volume(coin(9), 100, 60);
            each.trading.move(ETH, -0.04, 60);
            each.run(UNTIL_OVER);
        }

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET),
                new Story("C40", UP, ALERT, PEAKING, QUIET),
                new Story("C9", NONE, MOVE, FADING, QUIET),
                new Story("ETH", DOWN, MOVE, PEAKING, QUIET)), exchange.stories());
        assertEquals(exchange.reports, again.reports);
    }

    // Two exchanges

    @Test
    void sameCoinPumpsOnBoth() {
        exchange.withBybit().open();
        // After 10 minutes with the same price it is known to be one coin.
        exchange.run(400);
        assertTrue(exchange.links.stream().anyMatch(link -> link.ticker().equals("C7")),
                () -> "" + exchange.links);
        pumpOnBoth(COIN);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        assertEquals(Set.of("binance", "bybit"), venuesOf(exchange.onlyEvent()));
        assertEquals(10, exchange.onlyEvent().peakPriceChangePct(), 0.7);
    }

    @Test
    void sameTickerForTwoCoins() {
        Instrument one = coin(1);
        exchange.withBybit();
        exchange.bybit.add(onBybit(one), 40, VOLUME / 2);
        exchange.open();
        exchange.run(1_000);
        pumpOnBoth(one);
        exchange.run(UNTIL_OVER);

        assertEquals(Set.of(new Story("C1 (Binance)", UP, ALERT, PEAKING, QUIET),
                new Story("C1 (Bybit)", UP, ALERT, PEAKING, QUIET)),
                Set.copyOf(exchange.stories()));
        assertEquals(2, exchange.stories().size());
        assertTrue(exchange.links.stream().noneMatch(link -> link.ticker().equals("C1")));
    }

    @Test
    void pumpBeforeItIsJoined() {
        exchange.withBybit().open();
        Instrument fresh = Trading.pair("NEW", "USDT");
        exchange.list(fresh, 1, 5 * VOLUME);
        exchange.list(onBybit(fresh), 1.02, 5 * VOLUME);
        exchange.run(240);
        pumpOnBoth(fresh);
        assertEquals(Set.of("NEW (Binance)", "NEW (Bybit)"), names());
        exchange.run(UNTIL_OVER);

        List<Story> stories = exchange.stories();
        assertEquals(2, stories.size(), () -> "" + stories);
        assertEquals(List.of(QUIET, MERGED), stories.stream().map(Story::end).toList());
        assertEquals("NEW", stories.getFirst().coin());
        Event older = exchange.reports.getLast().event();
        assertEquals(QUIET, older.endReason());
        assertEquals(Set.of("binance", "bybit"), venuesOf(older));
    }

    @Test
    void oneExchangeDropsDuringAPump() {
        for (int dropped : List.of(0, ON_BYBIT)) {
            TestExchange each = new TestExchange().withBybit().joined(coins(1, 20)).open();
            moveOnBoth(each, COIN, 0.1, 60);
            each.run(40);
            Event before = each.onlyEvent();
            each.disconnect(dropped);
            each.run(20);
            moveOnBoth(each, COIN, -0.01, 30);
            each.run(UNTIL_OVER);

            assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), each.stories());
            assertTrue(each.reports.stream().noneMatch(r -> r.event().dataInterrupted()));
            assertEquals(before.id(), each.onlyEvent().id());
            assertEquals(10, each.onlyEvent().peakPriceChangePct(), 1);
            double shown = 0;
            for (TrackedEvent report : each.reports) {
                assertEquals(shown, report.event().priceChangePct(), 2.5, () -> "" + report);
                shown = report.event().priceChangePct();
            }
        }
    }

    @Test
    void bothDrop() {
        exchange.withBybit().joined(coins(1, 20)).open();
        moveOnBoth(exchange, COIN, 0.1, 60);
        exchange.run(40);
        exchange.disconnect(0);
        exchange.disconnect(ON_BYBIT);
        Instant dropped = now();
        exchange.run(20);
        assertTrue(exchange.onlyEvent().dataInterrupted());
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C7", UP, ALERT, BUILDING, DATA_LOST)), exchange.stories());
        assertEquals(300, Duration.between(dropped, exchange.onlyEvent().endedAt()).toSeconds(), 5);
    }

    @Test
    void oneExchangeRunsFourSecondsBehind() {
        for (int late : List.of(0, ON_BYBIT)) {
            TestExchange each = new TestExchange().withBybit().joined(coins(1, 20))
                    .delayed(late, 4_000).open();
            moveOnBoth(each, COIN, 0.1, 60);
            each.run(60);
            moveOnBoth(each, COIN, -0.01, 30);
            each.run(UNTIL_OVER);

            assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), each.stories());
            assertEquals(Set.of("binance", "bybit"), venuesOf(each.onlyEvent()));
        }
    }

    @Test
    void wholeMarketFallsOnBoth() {
        exchange.withBybit().joined(coins(1, 20)).joined(List.of(BTC, ETH)).open();
        for (Trading each : List.of(trading, exchange.bybit)) {
            each.pairs().forEach(pair -> {
                each.move(pair, -0.08, 300);
                each.volume(pair, 6, 300);
            });
        }
        exchange.run(300);
        for (Trading each : List.of(trading, exchange.bybit)) {
            each.pairs().forEach(pair -> each.move(pair, 0.01, 60));
        }
        exchange.run(UNTIL_OVER);

        assertEquals(Set.of(new Story("BTC", DOWN, ALERT, PEAKING, QUIET),
                new Story("ETH", DOWN, ALERT, PEAKING, QUIET)), Set.copyOf(exchange.stories()));
        assertEquals(2, exchange.stories().size());
    }

    @Test
    void aStockOnBybitIsComparedWithThoseOfBinance() {
        exchange.withBybit().open();
        List<Instrument> stocks = IntStream.rangeClosed(1, 5)
                .mapToObj(i -> Trading.pair("S" + i, "USDT")).toList();
        Instrument only = Trading.pair(BYBIT, "SX", "USDT");
        stocks.forEach(stock -> exchange.list(stock, 100, 5 * VOLUME));
        exchange.list(only, 100, 5 * VOLUME);
        exchange.run(700);
        stocks.forEach(stock -> trading.move(stock, -0.08, 300));
        exchange.bybit.move(only, -0.08, 300);
        exchange.run(UNTIL_OVER);
        assertEquals(List.of(), exchange.stories());

        exchange.bybit.move(only, -0.08, 300);
        exchange.run(UNTIL_OVER);
        assertEquals(Set.of("SX"), names());
    }

    @Test
    void aloneOnBybit() {
        Instrument only = onBybit(coin(9));
        exchange.withBybit();
        trading.remove(coin(9));
        exchange.open();
        exchange.bybit.move(only, 0.1, 60);
        exchange.bybit.volume(only, 15, 60);
        exchange.run(60);
        exchange.bybit.move(only, -0.01, 30);
        exchange.run(UNTIL_OVER);

        assertEquals(List.of(new Story("C9", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        assertEquals(Set.of("bybit"), venuesOf(exchange.onlyEvent()));
    }

    @Test
    void sameInputSameEventsOnTwoExchanges() {
        TestExchange again = new TestExchange();
        for (TestExchange each : List.of(exchange, again)) {
            each.withBybit().onConnection(1, coins(31, 60)).delayed(ON_BYBIT, 2_000).open();
            moveOnBoth(each, coin(3), 0.1, 60);
            each.run(500);
            moveOnBoth(each, COIN, 0.1, 60);
            pump(each, coin(40));
            each.bybit.volume(onBybit(coin(9)), 100, 60);
            each.run(100);
            each.restartScanner(5);
            each.run(UNTIL_OVER);
        }

        assertTrue(exchange.stories().size() >= 4, () -> "" + exchange.stories());
        assertEquals(exchange.links, again.links);
        assertEquals(exchange.reports, again.reports);
    }

    @Test
    void itDoesNotMatterWhichExchangeClosesASecondFirst() {
        List<List<Story>> stories = new ArrayList<>();
        for (int later : List.of(0, ON_BYBIT)) {
            TestExchange each = new TestExchange().withBybit().delayed(later, 100).open();
            each.run(400);
            moveOnBoth(each, COIN, 0.1, 60);
            each.run(60);
            moveOnBoth(each, COIN, -0.01, 30);
            each.run(UNTIL_OVER);
            stories.add(each.stories());
        }

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), stories.getFirst());
        assertEquals(stories.getFirst(), stories.getLast());
    }

    @Test
    void anExchangeThatIsNeverReadyChangesNothingOnTheOther() {
        TestExchange both = new TestExchange().withBybit().joined(coins(1, 20))
                .joined(List.of(BTC, ETH)).unready(BYBIT).delayed(0, 4_000);
        exchange.delayed(0, 4_000);
        for (TestExchange each : List.of(exchange, both)) {
            each.open();
            each.run(600);
            // It is liquid on Bybit and does not move there, but Bybit is not looked at yet.
            pump(each, COIN);
            each.run(60);
            each.disconnect(0);
            each.run(60);
            each.reconnect(0);
            each.run(UNTIL_OVER);
        }

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), exchange.stories());
        // What is remembered for a restart may have the start prices of Bybit's pairs too.
        assertEquals(exchange.reports.stream().map(TrackedEvent::event).toList(),
                both.reports.stream().map(TrackedEvent::event).toList());
    }

    /** The pump goes on all the time, so there is something to detect once Bybit is ready. */
    @Test
    void aPumpGoesOnThroughARestartThoughItsExchangeIsReadyLater() {
        for (int seconds : List.of(120, 400)) {
            TestExchange each = new TestExchange().withBybit();
            each.trading.remove(coin(9));
            each.open();
            each.bybit.move(onBybit(coin(9)), 0.6, 600);
            each.bybit.volume(onBybit(coin(9)), 15, 600);
            each.run(60);
            each.unready(BYBIT).restartScanner(5);
            each.run(seconds);
            each.warmUp(BYBIT);
            each.run(UNTIL_OVER);

            assertEquals(1, each.stories().size(), () -> seconds + " s: " + each.stories());
            assertEquals(ALERT, each.stories().getFirst().level());
            assertEquals(1, each.reports.stream().map(r -> r.event().alertedAt())
                    .filter(Objects::nonNull).distinct().count());
            assertTrue(each.reports.stream().noneMatch(r -> r.event().dataInterrupted()),
                    () -> seconds + " s");
            assertEquals(60, each.onlyEvent().peakPriceChangePct(), 5);
        }
    }

    @Test
    void anEventIsInterruptedIfAnExchangeThatIsNotReadyDeliversNothing() {
        exchange.withBybit();
        trading.remove(coin(9));
        exchange.open();
        exchange.bybit.move(onBybit(coin(9)), 0.1, 60);
        exchange.bybit.volume(onBybit(coin(9)), 15, 60);
        exchange.run(60);
        exchange.unready(BYBIT).restartScanner(5);
        exchange.run(30);
        assertFalse(exchange.onlyEvent().dataInterrupted());
        exchange.disconnect(ON_BYBIT);
        exchange.run(10);
        assertTrue(exchange.onlyEvent().dataInterrupted());
        exchange.run(UNTIL_OVER);

        assertEquals(DATA_LOST, exchange.stories().getFirst().end());
    }

    @Test
    void aPairThatIsNotReadyHoldsBackNoAlertOnTheOtherExchange() {
        TestExchange both = new TestExchange().withBybit().joined(coins(1, 20))
                .unready(onBybit(COIN));
        for (TestExchange each : List.of(exchange, both)) {
            each.open();
            // By then its volume makes it liquid on Bybit too.
            each.run(700);
            pump(each, COIN);
            each.run(UNTIL_OVER);
        }

        assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), both.stories());
        assertEquals(exchange.onlyEvent().alertedAt(), both.onlyEvent().alertedAt());
    }

    @Test
    void aRestartRenamesNothingWhileTheOtherExchangeIsDown() {
        Instrument one = coin(1);
        exchange.withBybit();
        exchange.bybit.add(onBybit(one), 40, VOLUME / 2);
        exchange.open();
        pump(exchange, one);
        assertEquals(Set.of("C1 (Binance)"), names());
        exchange.unready(BYBIT).disconnect(ON_BYBIT);
        exchange.restartWithout(ON_BYBIT);
        exchange.run(100);
        exchange.reconnect(ON_BYBIT);
        exchange.run(UNTIL_OVER);

        assertEquals(Set.of("C1 (Binance)"), names());
        assertEquals(1, exchange.stories().size());
    }

    @Test
    void anExchangeMayBeReadyLater() {
        for (String late : List.of(BINANCE, BYBIT)) {
            TestExchange each = new TestExchange().withBybit().joined(coins(1, 20)).unready(late)
                    .open();
            each.run(600);
            each.warmUp(late);
            each.run(310);
            assertEquals(List.of(), each.stories());
            moveOnBoth(each, COIN, 0.1, 60);
            each.run(60);
            moveOnBoth(each, COIN, -0.01, 30);
            each.run(UNTIL_OVER);

            assertEquals(List.of(new Story("C7", UP, ALERT, PEAKING, QUIET)), each.stories());
            assertEquals(Set.of("binance", "bybit"), venuesOf(each.onlyEvent()));
        }
    }

    @Test
    void aRestartRenamesNothing() {
        Instrument one = coin(1);
        exchange.withBybit().joined(List.of(COIN));
        exchange.bybit.add(onBybit(one), 40, VOLUME / 2);
        exchange.open();
        moveOnBoth(exchange, one, 0.1, 60);
        moveOnBoth(exchange, COIN, 0.1, 60);
        exchange.run(30);
        assertEquals(Set.of("C1 (Binance)", "C1 (Bybit)", "C7"), names());
        exchange.restartScanner(5);
        exchange.run(UNTIL_OVER);

        assertEquals(Set.of("C1 (Binance)", "C1 (Bybit)", "C7"), names());
        assertEquals(3, exchange.stories().size(), () -> "" + exchange.stories());
    }

    private void pumpOnBoth(Instrument pair) {
        moveOnBoth(exchange, pair, 0.1, 60);
        exchange.run(60);
        moveOnBoth(exchange, pair, -0.01, 30);
        exchange.run(30);
    }

    /** With a lot of volume if it goes up. */
    private static void moveOnBoth(TestExchange exchange, Instrument pair, double change,
                                   int seconds) {
        exchange.trading.move(pair, change, seconds);
        exchange.bybit.move(onBybit(pair), change, seconds);
        if (change > 0) {
            exchange.trading.volume(pair, 15, seconds);
            exchange.bybit.volume(onBybit(pair), 15, seconds);
        }
    }

    /** Every name that was published. */
    private Set<String> names() {
        return exchange.reports.stream().map(report -> report.event().coin())
                .collect(Collectors.toSet());
    }

    private static Set<String> venuesOf(Event event) {
        return event.venues().stream().map(Venue::exchange).collect(Collectors.toSet());
    }

    /** 10% up within a minute on a lot of volume. A little is lost again, so that it peaks. */
    private static void pump(TestExchange exchange, Instrument pair) {
        exchange.trading.move(pair, 0.1, 60);
        exchange.trading.volume(pair, 15, 60);
        exchange.run(60);
        exchange.trading.move(pair, -0.01, 30);
        exchange.run(30);
    }

    private void fallAndSettle(Instrument... pairs) {
        for (Instrument pair : pairs) {
            trading.move(pair, -0.05, 60);
            trading.volume(pair, 10, 60);
        }
        exchange.run(60);
        for (Instrument pair : pairs) {
            trading.move(pair, 0.005, 30);
        }
        exchange.run(UNTIL_OVER);
    }

    private static Set<Instrument> coins(int first, int last) {
        return IntStream.rangeClosed(first, last).mapToObj(TestExchange::coin)
                .collect(Collectors.toSet());
    }

    private Instant now() {
        return Instant.ofEpochMilli(trading.nowMs());
    }
}

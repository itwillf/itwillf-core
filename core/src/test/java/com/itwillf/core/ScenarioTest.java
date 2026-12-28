package com.itwillf.core;

import static com.itwillf.core.TestExchange.BTC;
import static com.itwillf.core.TestExchange.COIN;
import static com.itwillf.core.TestExchange.ETH;
import static com.itwillf.core.TestExchange.VOLUME;
import static com.itwillf.core.TestExchange.WBTC;
import static com.itwillf.core.TestExchange.coin;
import static com.itwillf.core.event.Direction.DOWN;
import static com.itwillf.core.event.Direction.NONE;
import static com.itwillf.core.event.Direction.UP;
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
import com.itwillf.core.market.Instrument;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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

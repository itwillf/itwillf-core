package com.itwillf.core;

import static com.itwillf.core.TestExchange.COIN;
import static com.itwillf.core.TestExchange.coin;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.MarketWatch.State;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.TestSettings;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** What it says about itself. The events that come out of it are in {@link ScenarioTest}. */
class MarketWatchTest {

    /** BTC, ETH, WBTC and 60 coins. */
    private static final double PAIRS = 63;

    private final TestExchange exchange = new TestExchange();

    @Test
    void nothingIsKnownBeforeTheFirstSecond() {
        MarketWatch watch = new MarketWatch("binance", TestSettings.DEFAULT,
                new CoinTable(Set.of(), Set.of(), Set.of(), Map.of(), Map.of()), UUID::randomUUID, e -> { });

        assertEquals(new State(0, 0, 0, 0), watch.state());
    }

    @Test
    void countsEventsAndDetections() {
        exchange.open();
        assertEquals(new State(0, 0, lastSecondMs(), 1), exchange.watch.state());

        exchange.trading.move(COIN, 0.1, 10);
        exchange.trading.volume(COIN, 15, 10);
        exchange.run(15);

        State during = exchange.watch.state();
        assertEquals(1, during.openEvents());
        assertTrue(during.detections() > 5 && during.detections() <= 15, () -> "" + during);
        assertEquals(new State(1, 0, during.lastSecondMs(), 1), exchange.watch.state());

        exchange.run(1_200);
        assertEquals(0, exchange.watch.state().openEvents());
    }

    @Test
    void theLastSecondIsThatOfTheFastestConnection() {
        exchange.onConnection(1, half()).delayed(1, 4_000).open();
        assertEquals(new State(0, 0, lastSecondMs(), 1), exchange.watch.state());

        exchange.watch.closed(new ClosedSecond("binance", 1, lastSecondMs() - 5_000, half(),
                Map.of(), Set.of()));

        assertEquals(lastSecondMs(), exchange.watch.state().lastSecondMs());
    }

    @Test
    void aSecondThatTurnsOutToBeIncompleteIsNotKnown() {
        exchange.open();

        exchange.watch.unknown(COIN, lastSecondMs() - 1_000);

        assertEquals(62 / PAIRS, exchange.watch.state().knownShare(), 1e-9);
    }

    @Test
    void pairsWithoutDataAreNotKnown() {
        exchange.onConnection(1, half()).open();
        exchange.disconnect(1);
        exchange.run(5);
        assertEquals(33 / PAIRS, exchange.watch.state().knownShare(), 1e-9);

        exchange.reconnect(1);
        exchange.run(5);
        assertEquals(1, exchange.watch.state().knownShare());
    }

    @Test
    void pairsWhoseSecondsStopAreNotKnownAfterAWhile() {
        exchange.onConnection(1, half()).open();
        // Nothing arrives, and nobody has noticed yet.
        exchange.delayed(1, 1_000_000).run(14);
        assertEquals(1, exchange.watch.state().knownShare());

        exchange.run(5);
        assertEquals(33 / PAIRS, exchange.watch.state().knownShare(), 1e-9);
    }

    @Test
    void onlyPairsThatAreWatchedCount() {
        exchange.open();
        exchange.bars.dropped(0, Set.of(COIN.symbol()));
        exchange.run(2);
        assertEquals(1, exchange.watch.state().knownShare());

        // Ready, but no second of it has come.
        exchange.watch.ready(Map.of(coin(99), OptionalLong.empty()));
        assertEquals(62 / PAIRS, exchange.watch.state().knownShare(), 1e-9);
    }

    /** With the usual network, a second closes 550 ms after its end. */
    private long lastSecondMs() {
        return exchange.trading.nowMs() - 1_000;
    }

    private static Set<Instrument> half() {
        return IntStream.rangeClosed(1, 30).mapToObj(TestExchange::coin)
                .collect(Collectors.toSet());
    }
}

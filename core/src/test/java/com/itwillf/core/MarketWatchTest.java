package com.itwillf.core;

import static com.itwillf.core.TestExchange.COIN;
import static com.itwillf.core.TestExchange.ON_BYBIT;
import static com.itwillf.core.TestExchange.coin;
import static com.itwillf.core.detect.Trading.pair;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.MarketWatch.Feed;
import com.itwillf.core.MarketWatch.State;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.TestSettings;
import com.itwillf.core.detect.Trading;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What it says about itself. The events that come out of it are in {@link ScenarioTest}. */
class MarketWatchTest {

    /** BTC, ETH, WBTC and 60 coins. */
    private static final double PAIRS = 63;

    private static final Instrument BINANCE = pair("binance", "XYZ", "USDT");
    private static final Instrument BYBIT = pair("bybit", "XYZ", "USDT");

    private final TestExchange exchange = new TestExchange();
    private MarketWatch watch;
    /** After how many seconds a coin was joined. */
    private final List<Integer> joined = new ArrayList<>();

    @BeforeEach
    void start() {
        startAgain();
    }

    @Test
    void nothingIsKnownBeforeTheFirstSecond() {
        assertEquals(new State(0, 0, Map.of("binance", new Feed(0, 0, Set.of()),
                "bybit", new Feed(0, 0, Set.of()))), watch.state());
    }

    @Test
    void countsEventsAndDetections() {
        exchange.open();
        assertEquals(state(0, 0, lastSecondMs()), exchange.watch.state());

        exchange.trading.move(COIN, 0.1, 10);
        exchange.trading.volume(COIN, 15, 10);
        exchange.run(15);

        State during = exchange.watch.state();
        assertEquals(1, during.openEvents());
        assertTrue(during.detections() > 5 && during.detections() <= 15, () -> "" + during);
        assertEquals(state(1, 0, feed(during).lastSecondMs()), exchange.watch.state());

        exchange.run(1_200);
        assertEquals(0, exchange.watch.state().openEvents());
    }

    @Test
    void theLastSecondIsThatOfTheFastestConnection() {
        exchange.onConnection(1, half()).delayed(1, 4_000).open();
        assertEquals(state(0, 0, lastSecondMs()), exchange.watch.state());

        exchange.watch.sink("binance").closed(new ClosedSecond("binance", 1, lastSecondMs() - 5_000, half(),
                Map.of(), Set.of()));

        assertEquals(lastSecondMs(), feed(exchange.watch.state()).lastSecondMs());
    }

    @Test
    void aSecondThatTurnsOutToBeIncompleteIsNotKnown() {
        exchange.open();

        exchange.watch.sink("binance").unknown(COIN, lastSecondMs() - 1_000);

        assertEquals(62 / PAIRS, feed(exchange.watch.state()).knownShare(), 1e-9);
    }

    @Test
    void pairsWithoutDataAreNotKnown() {
        exchange.onConnection(1, half()).open();
        exchange.disconnect(1);
        exchange.run(5);
        assertEquals(33 / PAIRS, feed(exchange.watch.state()).knownShare(), 1e-9);

        exchange.reconnect(1);
        exchange.run(5);
        assertEquals(1, feed(exchange.watch.state()).knownShare());
    }

    @Test
    void pairsWhoseSecondsStopAreNotKnownAfterAWhile() {
        exchange.onConnection(1, half()).open();
        // Nothing arrives, and nobody has noticed yet.
        exchange.delayed(1, 1_000_000).run(14);
        assertEquals(1, feed(exchange.watch.state()).knownShare());

        exchange.run(5);
        assertEquals(33 / PAIRS, feed(exchange.watch.state()).knownShare(), 1e-9);
    }

    @Test
    void onlyPairsThatAreWatchedCount() {
        exchange.open();
        exchange.bars.dropped(0, Set.of(COIN.symbol()));
        exchange.run(2);
        assertEquals(1, feed(exchange.watch.state()).knownShare());

        // Ready, but no second of it has come.
        exchange.watch.ready(Map.of(coin(99), OptionalLong.empty()));
        assertEquals(62 / PAIRS, feed(exchange.watch.state()).knownShare(), 1e-9);
    }

    @Test
    void everyExchangeHasItsOwnState() {
        exchange.withBybit().open();
        exchange.disconnect(ON_BYBIT);
        exchange.run(5);

        Map<String, Feed> feeds = exchange.watch.state().byExchange();
        assertEquals(List.of("binance", "bybit"), List.copyOf(feeds.keySet()));
        assertEquals(1, feeds.get("binance").knownShare());
        assertEquals(0, feeds.get("bybit").knownShare());
        assertThrows(IllegalArgumentException.class, () -> exchange.watch.sink("kraken"));
    }

    // When coins are compared. One pair of each exchange, without any history.

    @Test
    void showsWhatWasComparedLast() {
        assertEquals(Map.of(), watch.listings());

        seconds(0, 61, BINANCE, BYBIT);
        Map<Listing, Quote> first = watch.listings();
        assertEquals(Set.of(new Listing("binance", "XYZ"), new Listing("bybit", "XYZ")), first.keySet());
        first.values().forEach(quote -> assertTrue(quote.price() > 0, () -> "" + first));

        seconds(61, 100, BINANCE, BYBIT);
        assertSame(first, watch.listings());
        seconds(100, 130, BINANCE, BYBIT);
        assertNotSame(first, watch.listings());
    }

    @Test
    void joinedAfterTenMinutes() {
        seconds(0, 598, BINANCE, BYBIT);
        assertEquals(List.of(), joined);
        // The first check was at the first second, when only Binance had been heard.
        seconds(599, 700, BINANCE, BYBIT);
        assertEquals(List.of(660), joined);
    }

    @Test
    void clocksThatAreApartCountNoMinuteTwice() {
        for (int second = 0; second <= 700; second++) {
            close(BINANCE, second, 1);
            if (second >= 5) {
                close(BYBIT, second - 5, 1);
            }
        }
        assertEquals(List.of(660), joined);

        joined.clear();
        startAgain();
        for (int second = 0; second <= 700; second++) {
            close(BYBIT, second, 1);
            if (second >= 5) {
                close(BINANCE, second - 5, 1);
            }
        }
        assertEquals(List.of(660), joined);
    }

    @Test
    void aPauseOfBothStartsOver() {
        seconds(0, 580, BINANCE, BYBIT);
        seconds(700, 1_400, BINANCE, BYBIT);

        // At 700 the price of Bybit is too old, so the check at 760 is the first again.
        assertEquals(List.of(1_360), joined);
    }

    @Test
    void theLastPriceOfASilentExchangeDoesNotCount() {
        seconds(0, 90, BINANCE, BYBIT);
        seconds(91, 1_500, BINANCE);

        assertEquals(List.of(), joined);
    }

    @Test
    void aPairWithoutTradesKeepsItsPrice() {
        seconds(0, 90, BINANCE, BYBIT);
        for (int second = 91; second <= 700; second++) {
            close(BINANCE, second, 1);
            watch.sink("bybit").closed(new ClosedSecond("bybit", 0, ms(second), Set.of(BYBIT),
                    Map.of(), Set.of()));
        }

        assertEquals(List.of(660), joined);
    }

    @Test
    void goingOnWithEventsCountsNoExtraMinute() {
        seconds(0, 590, BINANCE, BYBIT);
        watch.resume(List.of(), List.of());
        seconds(591, 1_300, BINANCE, BYBIT);

        assertEquals(List.of(1_191), joined);
    }

    @Test
    void aTickerThatStandsForTwoCoinsOfOneExchangeIsNotJoined() {
        Instrument other = pair("bybit", "OLDXYZ", "USDT");
        for (int second = 0; second <= 1_300; second++) {
            close(BINANCE, second, 1);
            watch.sink("bybit").closed(new ClosedSecond("bybit", 0, ms(second),
                    Set.of(BYBIT, other), Map.of(BYBIT, bar(1), other, bar(1)), Set.of()));
        }

        assertEquals(List.of(), joined);
        Map<String, Feed> feeds = watch.state().byExchange();
        assertEquals(Set.of("XYZ"), feeds.get("bybit").sharedTickers());
        assertEquals(Set.of(), feeds.get("binance").sharedTickers());
    }

    private void startAgain() {
        CoinTable binance = new CoinTable(Set.of("USDT"), Set.of(), Set.of(), Map.of(), Map.of());
        CoinTable bybit = new CoinTable(Set.of("USDT"), Set.of(), Set.of(), Map.of(),
                Map.of("OLDXYZ", new Rename("XYZ", 1)));
        SequencedMap<String, CoinTable> coins = new LinkedHashMap<>();
        coins.put("binance", binance);
        coins.put("bybit", bybit);
        watch = new MarketWatch(coins, new CoinRules(Set.of(), Set.of()), TestSettings.DEFAULT,
                UUID::randomUUID, event -> { },
                link -> joined.add((int) ((link.joinedAt().toEpochMilli() - ms(1)) / 1_000)),
                detection -> { });
    }

    /** These seconds, the last one included, first of the one and then of the other. */
    private void seconds(int from, int to, Instrument... pairs) {
        for (int second = from; second <= to; second++) {
            for (Instrument pair : pairs) {
                close(pair, second, 1);
            }
        }
    }

    private void close(Instrument pair, int second, double price) {
        watch.sink(pair.exchange()).closed(new ClosedSecond(pair.exchange(), 0, ms(second),
                Set.of(pair), Map.of(pair, bar(price)), Set.of()));
    }

    private static Bar bar(double price) {
        return new Bar(price, price, price, price, 1, 1, 1);
    }

    /** Some seconds after the start of a minute. */
    private static long ms(int second) {
        return Trading.START + 17_000 + second * 1_000L;
    }

    private static State state(int openEvents, int detections, long lastSecondMs) {
        return new State(openEvents, detections,
                Map.of("binance", new Feed(lastSecondMs, 1, Set.of())));
    }

    private static Feed feed(State state) {
        return state.byExchange().get("binance");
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

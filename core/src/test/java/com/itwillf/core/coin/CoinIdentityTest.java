package com.itwillf.core.coin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CoinIdentityTest {

    private static final Listing BINANCE = new Listing("binance", "XYZ");
    private static final Listing BYBIT = new Listing("bybit", "XYZ");
    private static final CoinRules NO_RULES = new CoinRules(Set.of(), Set.of());
    private static final long START = 1_800_000_000_000L;

    private final CoinIdentity coins = identity(NO_RULES);

    private static CoinIdentity identity(CoinRules rules) {
        return new CoinIdentity(List.of("binance", "bybit"), rules);
    }

    private static long at(int minute) {
        return START + minute * 60_000L;
    }

    /** A check at which both traded just now. */
    private List<CoinLink> check(int minute, double binance, double bybit) {
        return coins.compare(at(minute), Map.of(
                BINANCE, new Quote(binance, at(minute)),
                BYBIT, new Quote(bybit, at(minute))));
    }

    private void checkNothingJoined(int from, int to, double binance, double bybit) {
        for (int minute = from; minute <= to; minute++) {
            assertEquals(List.of(), check(minute, binance, bybit), "minute " + minute);
        }
    }

    private static CoinLink link(int minute, double price, double otherPrice) {
        return new CoinLink("XYZ", "binance", "bybit", Instant.ofEpochMilli(at(minute)),
                price, otherPrice);
    }

    private void assertJoined(CoinIdentity identity) {
        assertEquals("XYZ", identity.key(BINANCE));
        assertEquals("XYZ", identity.key(BYBIT));
    }

    private void assertApart(CoinIdentity identity) {
        assertEquals("XYZ", identity.key(BINANCE));
        assertEquals("bybit:XYZ", identity.key(BYBIT));
    }

    @Test
    void eventsOfBinanceAreStoredUnderTheNameAlone() {
        assertEquals("XYZ", Listing.key("binance", "XYZ"));
        assertEquals("XYZUSDT", Listing.key("binance", "XYZUSDT"));
        assertEquals("bybit:XYZUSDT", Listing.key("bybit", "XYZUSDT"));
    }

    @Test
    void joinedAfterTenMinutes() {
        checkNothingJoined(0, 9, 1.00, 1.05);
        assertApart(coins);

        assertEquals(List.of(link(10, 1.00, 1.05)), check(10, 1.00, 1.05));
        assertJoined(coins);
        assertEquals(List.of(), check(11, 1.00, 1.05));
    }

    @Test
    void eitherPriceMayBeTheHigherOne() {
        checkNothingJoined(0, 9, 1.05, 1.00);

        assertEquals(List.of(link(10, 1.05, 1.00)), check(10, 1.05, 1.00));
    }

    @Test
    void aGapInPriceStartsOver() {
        checkNothingJoined(0, 8, 1, 1);
        checkNothingJoined(9, 9, 1, 1.051);
        checkNothingJoined(10, 19, 1, 1);

        assertEquals(List.of(link(20, 1, 1)), check(20, 1, 1));
    }

    @Test
    void anUnknownPriceStartsOver() {
        double[] unknown = {Double.NaN, 0, -1, Double.POSITIVE_INFINITY};
        for (double price : unknown) {
            CoinIdentityTest fresh = new CoinIdentityTest();
            fresh.checkNothingJoined(0, 8, 1, 1);
            fresh.checkNothingJoined(9, 9, price, price);
            fresh.checkNothingJoined(10, 19, 1, 1);
            assertEquals(1, fresh.check(20, 1, 1).size(), "after " + price);
        }
    }

    @Test
    void aMissingListingStartsOver() {
        checkNothingJoined(0, 8, 1, 1);
        assertEquals(List.of(), coins.compare(at(9), Map.of(BINANCE, new Quote(1, at(9)))));
        checkNothingJoined(10, 19, 1, 1);

        assertEquals(1, check(20, 1, 1).size());
    }

    @Test
    void aSideWithoutATradeIsNotJoined() {
        Quote stale = new Quote(1, at(0) - 1);
        for (int minute = 0; minute <= 12; minute++) {
            assertEquals(List.of(), coins.compare(at(minute),
                    Map.of(BINANCE, new Quote(1, at(minute)), BYBIT, stale)));
        }
        assertApart(coins);

        // the first trade since the run began is enough, even one at the time of its first check
        assertEquals(List.of(link(13, 1, 1)), coins.compare(at(13),
                Map.of(BINANCE, new Quote(1, at(13)), BYBIT, new Quote(1, at(0)))));
    }

    @Test
    void staysJoined() {
        checkNothingJoined(0, 9, 1, 1);
        check(10, 1, 1);

        checkNothingJoined(11, 30, 1, 40);
        assertJoined(coins);

        CoinIdentity restarted = identity(NO_RULES);
        restarted.load(List.of(link(10, 1, 1)));
        restarted.compare(at(31), Map.of(BINANCE, new Quote(1, at(31)),
                BYBIT, new Quote(40, at(31))));
        assertJoined(restarted);
        assertEquals("XYZ", restarted.name(BYBIT));
    }

    @Test
    void separateOverridesAStoredLink() {
        CoinIdentity separate = identity(new CoinRules(Set.of(), Set.of("XYZ")));
        assertApart(separate);
        separate.load(List.of(link(0, 1, 1)));
        assertApart(separate);

        for (int minute = 0; minute <= 12; minute++) {
            assertEquals(List.of(), separate.compare(at(minute), Map.of(
                    BINANCE, new Quote(1, at(minute)), BYBIT, new Quote(1, at(minute)))));
        }
        assertApart(separate);
        assertEquals("XYZ (Bybit)", separate.name(BYBIT));
    }

    @Test
    void joinedNeedsNoPrices() {
        CoinIdentity joined = identity(new CoinRules(Set.of("XYZ"), Set.of()));
        assertJoined(joined);

        for (int minute = 0; minute <= 12; minute++) {
            assertEquals(List.of(), joined.compare(at(minute), Map.of(
                    BINANCE, new Quote(1, at(minute)), BYBIT, new Quote(1, at(minute)))));
        }
        joined.compare(at(13), Map.of(BINANCE, new Quote(Double.NaN, 0),
                BYBIT, new Quote(Double.NaN, 0)));
        assertJoined(joined);
        assertEquals("XYZ", joined.name(BINANCE));
        assertEquals("XYZ", joined.name(BYBIT));
    }

    @Test
    void names() {
        // nothing is listed before the first check
        assertEquals("XYZ", coins.name(BYBIT));

        check(0, 1, 2);
        assertEquals("XYZ (Binance)", coins.name(BINANCE));
        assertEquals("XYZ (Bybit)", coins.name(BYBIT));

        coins.compare(at(1), Map.of(BYBIT, new Quote(2, at(1))));
        assertEquals("XYZ", coins.name(BYBIT));

        check(2, 1, 2);
        assertEquals("XYZ (Bybit)", coins.name(BYBIT));

        checkNothingJoined(3, 12, 1, 1);
        assertEquals("XYZ (Bybit)", coins.name(BYBIT));
        check(13, 1, 1);
        assertEquals("XYZ", coins.name(BINANCE));
        assertEquals("XYZ", coins.name(BYBIT));
    }

    @Test
    void onlyTheSameTickerIsCompared() {
        Listing other = new Listing("bybit", "ABC");
        for (int minute = 0; minute <= 12; minute++) {
            assertEquals(List.of(), coins.compare(at(minute), Map.of(
                    BINANCE, new Quote(1, at(minute)), other, new Quote(1, at(minute)))));
        }
        assertEquals("bybit:ABC", coins.key(other));
        assertEquals("ABC", coins.name(other));
    }

    @Test
    void threeExchanges() {
        CoinIdentity three = new CoinIdentity(List.of("c", "a", "b"), NO_RULES);
        Listing a = new Listing("a", "XYZ");
        Listing b = new Listing("b", "XYZ");
        Listing c = new Listing("c", "XYZ");
        assertEquals("a:XYZ", three.key(a));

        three.load(List.of(new CoinLink("XYZ", "a", "b", Instant.EPOCH, 1, 1),
                new CoinLink("XYZ", "b", "c", Instant.EPOCH, 1, 1)));

        for (Listing listing : List.of(a, b, c)) {
            assertEquals("c:XYZ", three.key(listing), listing.exchange());
        }
    }

    @Test
    void threeExchangesAreJoinedByTwoLinks() {
        // the list's order gives the key, the alphabet the order within a link
        CoinIdentity three = new CoinIdentity(List.of("c", "b", "a"), NO_RULES);
        Map<Listing, Quote> listings = new HashMap<>();
        List<CoinLink> links = List.of();
        for (int minute = 0; minute <= 10; minute++) {
            for (String exchange : List.of("c", "b", "a")) {
                listings.put(new Listing(exchange, "XYZ"), new Quote(1, at(minute)));
            }
            links = three.compare(at(minute), listings);
        }

        assertEquals(List.of(new CoinLink("XYZ", "a", "b", Instant.ofEpochMilli(at(10)), 1, 1),
                new CoinLink("XYZ", "a", "c", Instant.ofEpochMilli(at(10)), 1, 1)), links);
        for (String exchange : List.of("a", "b", "c")) {
            assertEquals("c:XYZ", three.key(new Listing(exchange, "XYZ")), exchange);
            assertEquals("XYZ", three.name(new Listing(exchange, "XYZ")), exchange);
        }
    }
}

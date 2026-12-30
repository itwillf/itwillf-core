package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.CoinTable.Rename;
import com.itwillf.core.detect.CoinTable.Tracker;
import com.itwillf.scanner.detect.CoinsFile.Coins;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class CoinsFileTest {

    private static final Set<String> BOTH = Set.of("binance", "bybit");
    private static final String SMALL = """
            dollars: [USDT]
            fiat: [EUR]
            gold: [PAXG]
            trackers:
              WBTC: {tracks: BTC}
            joined: [ABC]
            separate: [XYZ]
            binance:
              dollars: [U]
              stocks: [QQQB]
              trackers:
                SQQQB: {tracks: QQQB, leverage: -3}
              renames:
                1000CAT: {coin: CAT, units: 1000}
            bybit:
              fiat: [AEDZ]
              gold: [GLDX]
              stocks: [AAPLX]
              renames:
                NEIROCTO: {coin: NEIRO}
            """;

    private final Coins coins = CoinsFile.read(BOTH);
    private final CoinTable binance = coins.byExchange().get("binance");
    private final CoinTable bybit = coins.byExchange().get("bybit");

    @Test
    void readsEveryListOfEachExchange() {
        CoinTable binance = new CoinTable(Set.of("USDT", "U"), Set.of("EUR", "PAXG"),
                Set.of("QQQB"),
                Map.of("WBTC", new Tracker("BTC", 1), "SQQQB", new Tracker("QQQB", -3)),
                Map.of("1000CAT", new Rename("CAT", 1_000)));
        CoinTable bybit = new CoinTable(Set.of("USDT"), Set.of("EUR", "PAXG", "AEDZ", "GLDX"),
                Set.of("AAPLX"), Map.of("WBTC", new Tracker("BTC", 1)),
                Map.of("NEIROCTO", new Rename("NEIRO", 1)));

        assertEquals(new Coins(Map.of("binance", binance, "bybit", bybit), Set.of("ABC"),
                Set.of("XYZ")), CoinsFile.parse(SMALL, BOTH));
        assertEquals(Map.of("binance", binance),
                CoinsFile.parse(SMALL, Set.of("binance")).byExchange());
    }

    @Test
    void theRealFileKnowsTheUsualNames() {
        assertEquals(new Reference.Coin("QQQB", -3), binance.referenceOf("SQQQB"));
        assertEquals(new Reference.Stocks(), binance.referenceOf("AAPLB"));
        assertEquals(new Reference.Stocks(), bybit.referenceOf("AAPLX"));
        assertEquals(new Reference.Coin("SOL", 1), bybit.referenceOf("BBSOL"));
        assertEquals(new Reference.Coin("ETH", 1), bybit.referenceOf("METH"));
        assertEquals(new Reference.Coin("ETH", 1), bybit.referenceOf("STETH"));
        for (CoinTable table : List.of(binance, bybit)) {
            assertEquals(new Reference.Coin("BTC", 1), table.referenceOf("WBTC"));
            for (String base : List.of("USDC", "EUR", "PAXG", "XAUT", "BTC", "ETH")) {
                assertEquals(new Reference.Nothing(), table.referenceOf(base), base);
            }
            // Coins that end like a stock or a leveraged token.
            for (String base : List.of("ARB", "BB", "BNB", "CKB", "DGB", "SHIB", "TRB", "YB", "JUP",
                    "AVAX", "TRX", "STX", "SNX", "MX", "SPX", "FRAX")) {
                assertEquals(new Reference.CryptoMarket(), table.referenceOf(base), base);
            }
        }
    }

    @Test
    void aStockOfOneExchangeIsACoinOnTheOther() {
        assertEquals(new Reference.Stocks(), binance.referenceOf("BBB"));
        assertEquals(new Reference.CryptoMarket(), bybit.referenceOf("BBB"));
        assertEquals(new Reference.CryptoMarket(), binance.referenceOf("AAPLX"));
    }

    /** Bybit had another coin of that name until July 2026. */
    @Test
    void uIsADollarOnBinanceOnly() {
        assertTrue(binance.dollars().contains("U"));
        assertFalse(bybit.dollars().contains("U"));
        assertEquals(new Reference.CryptoMarket(), bybit.referenceOf("U"));
    }

    /** One of these would count as 1 USD as a quote currency, though it is worth more. */
    @Test
    void aDollarThatEarnsInterestIsNotADollar() {
        assertFalse(bybit.dollars().contains("USDY"));
        assertEquals(new Reference.Nothing(), bybit.referenceOf("USDY"));
        assertTrue(bybit.dollars().containsAll(Set.of("PYUSD", "USDG", "USDTB", "USAT")));
    }

    @Test
    void theRealFileKnowsTheNamesOfTheSameCoin() {
        assertEquals("CAT", binance.ticker("1000CAT"));
        assertEquals(1_000, binance.units("1000CAT"));
        assertEquals("BABYDOGE", binance.ticker("1MBABYDOGE"));
        assertEquals(1_000_000, binance.units("1MBABYDOGE"));
        assertEquals("1000CAT", bybit.ticker("1000CAT"));
        assertEquals("BEAMX", bybit.ticker("BEAM"));
        assertEquals("BEAM", binance.ticker("BEAM"));
    }

    /** Their prices cannot tell: docs/tuning/2027-01-step-4.md. */
    @Test
    void theRealFileJoinsWhatPricesDoNot() {
        assertEquals(Set.of("INIT", "USDT/AED", "USDT/BRL"), coins.joined());
        assertEquals(Set.of(), coins.separate());
    }

    @Test
    void noNameIsInTwoLists() {
        coins.byExchange().forEach((exchange, table) -> {
            Set<String> seen = new HashSet<>();
            for (Set<String> names : List.of(table.dollars(), table.standalone(), table.stocks(),
                    table.trackers().keySet())) {
                for (String name : names) {
                    assertTrue(seen.add(name), exchange + " " + name);
                }
            }
        });
    }

    @Test
    void everyTrackerFollowsACoinThatExistsAndIsNoTracker() {
        coins.byExchange().forEach((exchange, table) -> {
            Set<String> existing = new HashSet<>(table.stocks());
            existing.addAll(Set.of("BTC", "ETH", "SOL"));
            table.trackers().forEach((name, tracker) -> {
                assertTrue(existing.contains(tracker.coin()), name + " tracks " + tracker.coin());
                assertFalse(table.trackers().containsKey(tracker.coin()), name);
            });
        });
    }

    @Test
    void aMisspelledKeyFailsWithItsName() {
        assertFailsNaming("glod", SMALL.replace("gold: [PAXG]", "glod: [PAXG]"));
        assertFailsNaming("bibyt", SMALL.replace("bybit:", "bibyt:"));
        assertFailsNaming("leverge", SMALL.replace("leverage:", "leverge:"));
        assertFailsNaming("track", SMALL.replace("tracks: BTC", "track: BTC"));
        assertFailsNaming("bybit.stoks", SMALL.replace("stocks: [AAPLX]", "stoks: [AAPLX]"));
        assertFailsNaming("unit", SMALL.replace("units:", "unit:"));
        // Stocks are those of one exchange.
        assertFailsNaming("stocks", SMALL + "stocks: [ABC]\n");
    }

    @Test
    void aSectionIsCheckedEvenIfItsExchangeIsOff() {
        String yaml = SMALL.replace("stocks: [AAPLX]", "stoks: [AAPLX]");
        assertFailsNaming("stoks", () -> CoinsFile.parse(yaml, Set.of("binance")));
    }

    @Test
    void aMissingListOrExchangeFailsWithItsName() {
        assertFailsNaming("gold", SMALL.replace("gold: [PAXG]\n", ""));
        assertFailsNaming("joined", SMALL.replace("joined: [ABC]\n", ""));
        assertFailsNaming("bybit",
                () -> CoinsFile.parse(SMALL.substring(0, SMALL.indexOf("bybit:")), BOTH));
        assertFailsNaming("kraken", () -> CoinsFile.parse(SMALL, Set.of("kraken")));
    }

    @Test
    void aValueOfTheWrongKindFailsWithItsPlace() {
        assertFailsNaming("binance.stocks", SMALL.replace("[QQQB]", "[ON]")); // YAML reads ON as true.
        assertFailsNaming("dollars", SMALL.replace("[USDT]", "USDT"));
        assertFailsNaming("WBTC", SMALL.replace("{tracks: BTC}", "BTC"));
        assertFailsNaming("SQQQB", SMALL.replace("-3", "short"));
        assertFailsNaming("SQQQB", SMALL.replace("-3", "0"));
        assertFailsNaming("NEIROCTO", SMALL.replace("{coin: NEIRO}", "{units: 1}"));
    }

    @Test
    void unitsAreAboveZero() {
        for (String units : List.of("0", "-1", ".inf", ".nan", "many")) {
            assertFailsNaming("1000CAT", SMALL.replace("units: 1000", "units: " + units));
        }
    }

    @Test
    void aTrackerListedTwiceFails() {
        assertFailsNaming("WBTC", SMALL.replace("trackers:\n  WBTC: {tracks: BTC}\n",
                "trackers:\n  WBTC: {tracks: BTC}\n  WBTC: {tracks: ETH}\n"));
        // Once for every exchange, and once more for this one.
        assertFailsNaming("WBTC", SMALL + "  trackers: {WBTC: {tracks: ETH}}\n");
    }

    @Test
    void aTickerCannotBeBothJoinedAndSeparate() {
        assertFailsNaming("ABC", SMALL.replace("separate: [XYZ]", "separate: [XYZ, ABC]"));
    }

    @Test
    void twoRenamesToTheSameCoinFail() {
        String second = "    1000CAT: {coin: CAT, units: 1000}\n    1MCAT: {coin: CAT, units: 1000000}\n";
        assertFailsNaming("binance.renames.CAT",
                SMALL.replace("    1000CAT: {coin: CAT, units: 1000}\n", second));
        // On another exchange it is the same coin.
        CoinsFile.parse(SMALL.replace("{coin: NEIRO}", "{coin: CAT}"), BOTH);
    }

    @Test
    void aRenameToANameThatIsRenamedFails() {
        assertFailsNaming("NEIRO", SMALL + "    NEIRO: {coin: OTHER}\n");
        assertFailsNaming("NEIROCTO", SMALL.replace("{coin: NEIRO}", "{coin: NEIROCTO}"));
    }

    /** They are about tickers, and nothing has that ticker on the exchange that renames it. */
    @Test
    void aRenamedNameCannotBeJoinedOrSeparate() {
        for (String list : List.of("joined: [ABC", "separate: [XYZ")) {
            String yaml = SMALL.replace(list, list + ", NEIROCTO");
            assertFailsNaming("NEIROCTO", yaml);
            assertFailsNaming("NEIROCTO", () -> CoinsFile.parse(yaml, Set.of("binance")));
            CoinsFile.parse(SMALL.replace(list, list + ", NEIRO"), BOTH);
        }
    }

    private static void assertFailsNaming(String name, String yaml) {
        assertFailsNaming(name, () -> CoinsFile.parse(yaml, BOTH));
    }

    private static void assertFailsNaming(String name, Executable parse) {
        String message = assertThrows(RuntimeException.class, parse).getMessage();
        assertTrue(message.contains(name), message);
    }
}

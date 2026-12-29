package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Reference;
import com.itwillf.core.detect.CoinTable.Tracker;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CoinsFileTest {

    private static final String SMALL = """
            dollars: [USDT]
            fiat: [EUR]
            gold: [PAXG]
            stocks: [QQQB]
            trackers:
              WBTC: {tracks: BTC}
              SQQQB: {tracks: QQQB, leverage: -3}
            """;

    @Test
    void readsEveryList() {
        assertEquals(new CoinTable(Set.of("USDT"), Set.of("EUR", "PAXG"), Set.of("QQQB"),
                        Map.of("WBTC", new Tracker("BTC", 1), "SQQQB", new Tracker("QQQB", -3))),
                CoinsFile.parse(SMALL));
    }

    @Test
    void theRealFileKnowsTheUsualNames() {
        CoinTable coins = CoinsFile.read();

        assertEquals(new Reference.Coin("BTC", 1), coins.referenceOf("WBTC"));
        assertEquals(new Reference.Coin("QQQB", -3), coins.referenceOf("SQQQB"));
        assertEquals(new Reference.Stocks(), coins.referenceOf("AAPLB"));
        for (String base : List.of("USDC", "EUR", "PAXG", "BTC", "ETH")) {
            assertEquals(new Reference.Nothing(), coins.referenceOf(base), base);
        }
        // Coins that end like a stock or a leveraged token.
        for (String base : List.of("ARB", "BB", "BNB", "CKB", "DGB", "SHIB", "TRB", "YB", "JUP")) {
            assertEquals(new Reference.CryptoMarket(), coins.referenceOf(base), base);
        }
    }

    @Test
    void noNameIsInTwoLists() {
        CoinTable coins = CoinsFile.read();
        Set<String> seen = new HashSet<>();
        for (Set<String> names : List.of(coins.dollars(), coins.standalone(), coins.stocks(),
                coins.trackers().keySet())) {
            for (String name : names) {
                assertTrue(seen.add(name), name);
            }
        }
    }

    @Test
    void everyTrackerFollowsACoinThatExistsAndIsNoTracker() {
        CoinTable coins = CoinsFile.read();
        Set<String> existing = new HashSet<>(coins.stocks());
        existing.addAll(Set.of("BTC", "ETH", "SOL"));
        coins.trackers().forEach((name, tracker) -> {
            assertTrue(existing.contains(tracker.coin()), name + " tracks " + tracker.coin());
            assertFalse(coins.trackers().containsKey(tracker.coin()), name);
        });
    }

    @Test
    void aMisspelledKeyFailsWithItsName() {
        assertFailsNaming("stoks", SMALL.replace("stocks:", "stoks:"));
        assertFailsNaming("leverge", SMALL.replace("leverage:", "leverge:"));
        assertFailsNaming("track", SMALL.replace("tracks: BTC", "track: BTC"));
    }

    @Test
    void aMissingListFailsWithItsName() {
        assertFailsNaming("gold", SMALL.replace("gold: [PAXG]\n", ""));
    }

    @Test
    void aValueOfTheWrongKindFailsWithItsPlace() {
        assertFailsNaming("stocks", SMALL.replace("[QQQB]", "[ON]")); // YAML reads ON as true.
        assertFailsNaming("dollars", SMALL.replace("[USDT]", "USDT"));
        assertFailsNaming("WBTC", SMALL.replace("{tracks: BTC}", "BTC"));
        assertFailsNaming("SQQQB", SMALL.replace("-3", "short"));
        assertFailsNaming("SQQQB", SMALL.replace("-3", "0"));
    }

    @Test
    void aTrackerListedTwiceFails() {
        assertFailsNaming("WBTC", SMALL + "  WBTC: {tracks: ETH}\n");
    }

    private static void assertFailsNaming(String name, String yaml) {
        String message = assertThrows(RuntimeException.class, () -> CoinsFile.parse(yaml))
                .getMessage();
        assertTrue(message.contains(name), message);
    }
}

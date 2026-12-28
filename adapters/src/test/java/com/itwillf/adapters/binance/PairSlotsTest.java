package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PairSlotsTest {

    private static Instrument pair(int i) {
        return new Instrument("binance", "A" + i + "USDT", "A" + i, "USDT");
    }

    private static List<Instrument> pairs(int count) {
        return new ArrayList<>(IntStream.range(0, count).mapToObj(PairSlotsTest::pair).toList());
    }

    private static PairSlots.Change added(int connection, int... pairs) {
        return new PairSlots.Change(connection,
                Set.copyOf(IntStream.of(pairs).mapToObj(PairSlotsTest::pair).toList()), Set.of());
    }

    @Test
    void spreadsPairsEvenly() {
        List<PairSlots.Change> changes = new PairSlots(400).update(pairs(1_000));

        assertEquals(List.of(0, 1, 2), changes.stream().map(PairSlots.Change::connection).toList());
        assertEquals(List.of(334, 333, 333), changes.stream().map(c -> c.added().size()).toList());
        for (int i = 0; i < 1_000; i++) {
            assertTrue(changes.get(i % 3).added().contains(pair(i)), "pair " + i);
        }
    }

    @Test
    void aNewPairJoinsTheEmptiestConnection() {
        PairSlots slots = new PairSlots(3);
        List<Instrument> listed = pairs(6); // 0: 0 2 4, 1: 1 3 5
        slots.update(listed);
        listed.remove(pair(1));
        listed.remove(pair(3));
        listed.remove(pair(4));

        assertEquals(List.of(
                new PairSlots.Change(0, Set.of(), Set.of(pair(4))),
                new PairSlots.Change(1, Set.of(), Set.of(pair(1), pair(3)))), slots.update(listed));
        listed.add(pair(6));
        assertEquals(List.of(added(1, 6)), slots.update(listed));
    }

    @Test
    void opensAConnectionWhenAllAreFull() {
        PairSlots slots = new PairSlots(2);
        slots.update(pairs(4));

        assertEquals(List.of(added(2, 4)), slots.update(pairs(5)));
    }

    @Test
    void nothingChangedMeansNoChanges() {
        PairSlots slots = new PairSlots(2);
        slots.update(pairs(5));

        assertEquals(List.of(), slots.update(pairs(5).reversed()));
    }
}

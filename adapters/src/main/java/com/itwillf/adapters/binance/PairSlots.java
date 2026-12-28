package com.itwillf.adapters.binance;

import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Which pairs belong to which connection. Existing pairs never move. */
final class PairSlots {

    /** What one connection has to subscribe to and unsubscribe from. */
    record Change(int connection, Set<Instrument> added, Set<Instrument> removed) {}

    private final int pairsPerConnection;
    private final List<Set<Instrument>> connections = new ArrayList<>();

    PairSlots(int pairsPerConnection) {
        this.pairsPerConnection = pairsPerConnection;
    }

    /** Takes the new pair list and returns the connections it changes, lowest number first. */
    List<Change> update(Collection<Instrument> listed) {
        Set<Instrument> fresh = new LinkedHashSet<>(listed);
        List<Set<Instrument>> removed = new ArrayList<>();
        int pairs = 0;
        for (Set<Instrument> held : connections) {
            Set<Instrument> gone = new LinkedHashSet<>(held);
            gone.removeAll(fresh);
            held.removeAll(gone);
            fresh.removeAll(held);
            removed.add(gone);
            pairs += held.size();
        }
        while ((long) connections.size() * pairsPerConnection < pairs + fresh.size()) {
            connections.add(new LinkedHashSet<>());
            removed.add(new LinkedHashSet<>());
        }
        List<Set<Instrument>> added = new ArrayList<>();
        connections.forEach(held -> added.add(new LinkedHashSet<>()));
        // Filling the emptiest first also spreads neighbours in the list, which keeps busy pairs apart.
        for (Instrument pair : fresh) {
            int emptiest = 0;
            for (int i = 1; i < connections.size(); i++) {
                if (connections.get(i).size() < connections.get(emptiest).size()) {
                    emptiest = i;
                }
            }
            connections.get(emptiest).add(pair);
            added.get(emptiest).add(pair);
        }
        List<Change> changes = new ArrayList<>();
        for (int i = 0; i < connections.size(); i++) {
            if (!added.get(i).isEmpty() || !removed.get(i).isEmpty()) {
                changes.add(new Change(i, Collections.unmodifiableSet(added.get(i)),
                        Collections.unmodifiableSet(removed.get(i))));
            }
        }
        return changes;
    }
}

package com.itwillf.scanner.detect;

import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Instrument;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Which pairs the connections of an exchange deliver. Told by the market loop's thread, in the
 * order of the messages; may be asked from any.
 */
public final class Coverage {

    private enum State {
        /** Down, or it may not have subscribed to all of its pairs yet. */
        INCOMPLETE,
        /** Subscribed to all, but no second has come since. */
        UP,
        DELIVERING
    }

    // Used by the loop's thread only.
    private final Map<Integer, State> states = new HashMap<>();
    private final Map<Integer, Set<Instrument>> delivered = new HashMap<>();

    private volatile Set<Instrument> pairs = Set.of();
    private volatile boolean complete;
    private volatile boolean begun;

    public void connected(ConnectionState connection) {
        states.put(connection.connection(), connection.up() ? State.UP : State.INCOMPLETE);
        complete = false;
    }

    public void closed(ClosedSecond second) {
        int connection = second.connection();
        Set<Instrument> before = delivered.put(connection, second.pairs());
        if (before != second.pairs()) {
            Set<Instrument> all = new HashSet<>();
            delivered.values().forEach(all::addAll);
            pairs = Set.copyOf(all);
        }
        State state = states.putIfAbsent(connection, State.INCOMPLETE);
        if (state == null) {
            complete = false;
        } else if (state == State.UP) {
            states.put(connection, State.DELIVERING);
            // Connections are counted from 0, so a higher number tells of the ones before it.
            int highest = states.keySet().stream().mapToInt(number -> number).max().orElseThrow();
            complete = highest == states.size() - 1
                    && states.values().stream().allMatch(each -> each == State.DELIVERING);
        }
        begun = true;
    }

    /** The pairs of the latest second of every connection, unknown or not. */
    public Set<Instrument> pairs() {
        return pairs;
    }

    /** Whether every connection heard of has delivered a second with all of its pairs. */
    public boolean isComplete() {
        return complete;
    }

    /** Whether any connection has delivered a second. */
    boolean hasBegun() {
        return begun;
    }
}

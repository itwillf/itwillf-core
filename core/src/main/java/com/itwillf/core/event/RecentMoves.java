package com.itwillf.core.event;

import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.Detection;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalDouble;

/** The latest price detections, to tell whether another exchange saw the same move. */
final class RecentMoves {

    /** How far apart the detections on two exchanges may be. */
    private static final long CONFIRMS_MS = 60_000;
    /** Longer, since one exchange may run up to a minute behind the other. */
    private static final long KEPT_MS = 2 * CONFIRMS_MS;

    private final Map<Side, Deque<Move>> moves = new HashMap<>();

    private record Side(Listing listing, Direction direction) {
    }

    private record Move(long atMs, double strength) {
    }

    void add(Listing listing, Detection detection) {
        if (!detection.price()) {
            return;
        }
        Deque<Move> latest = moves.computeIfAbsent(
                new Side(listing, CoinEvent.directionOf(detection)), side -> new ArrayDeque<>());
        while (!latest.isEmpty() && latest.getFirst().atMs() < detection.atMs() - KEPT_MS) {
            latest.removeFirst();
        }
        latest.addLast(new Move(detection.atMs(), detection.strength()));
    }

    /**
     * The strength of the strongest one in this detection's direction on one of these listings.
     * Empty if there is none, or if this is not a price detection.
     */
    OptionalDouble confirming(Detection detection, Iterable<Listing> elsewhere) {
        OptionalDouble strongest = OptionalDouble.empty();
        if (!detection.price()) {
            return strongest;
        }
        for (Listing listing : elsewhere) {
            Deque<Move> latest = moves.get(new Side(listing, CoinEvent.directionOf(detection)));
            if (latest == null) {
                continue;
            }
            for (Move move : latest) {
                if (Math.abs(detection.atMs() - move.atMs()) <= CONFIRMS_MS
                        && move.strength() > strongest.orElse(Double.NEGATIVE_INFINITY)) {
                    strongest = OptionalDouble.of(move.strength());
                }
            }
        }
        return strongest;
    }
}

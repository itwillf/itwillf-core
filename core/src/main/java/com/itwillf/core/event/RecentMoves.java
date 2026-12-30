package com.itwillf.core.event;

import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.Detection;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * The latest price detections, with their own strength, to tell whether another exchange saw the
 * same move.
 */
final class RecentMoves {

    /** How far apart two detections of one move may be. */
    private static final long CONFIRMS_MS = 60_000;
    /** Longer, since one exchange may run up to a minute behind the other. */
    private static final long KEPT_MS = 2 * CONFIRMS_MS;

    private final Map<Side, Deque<Detection>> moves = new HashMap<>();

    private record Side(Listing listing, Direction direction) {
    }

    void add(Listing listing, Detection detection) {
        if (!detection.price()) {
            return;
        }
        Deque<Detection> latest = moves.computeIfAbsent(
                new Side(listing, CoinEvent.directionOf(detection)), side -> new ArrayDeque<>());
        while (!latest.isEmpty() && latest.getFirst().atMs() < detection.atMs() - KEPT_MS) {
            latest.removeFirst();
        }
        latest.addLast(detection);
    }

    /**
     * The strongest one in this detection's direction on one of these listings; of two that are
     * equal, the later one. Null if there is none, or if this is not a price detection.
     */
    Detection confirming(Detection detection, Iterable<Listing> elsewhere) {
        if (!detection.price()) {
            return null;
        }
        Detection strongest = null;
        for (Listing listing : elsewhere) {
            Deque<Detection> latest = moves.get(new Side(listing, CoinEvent.directionOf(detection)));
            if (latest == null) {
                continue;
            }
            for (Detection move : latest) {
                if (Math.abs(detection.atMs() - move.atMs()) <= CONFIRMS_MS
                        && (strongest == null || move.strength() >= strongest.strength())) {
                    strongest = move;
                }
            }
        }
        return strongest;
    }
}

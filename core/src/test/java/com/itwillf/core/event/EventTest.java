package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventTest {

    private static final Instant T0 = Instant.parse("2026-12-25T10:00:00Z");
    private static final Venue VENUE =
            new Venue("binance", "XYZUSDT", 18.0, 12.0, "https://example.com/XYZUSDT");

    private static Event event(String coin, double priceChangePct, double strength, List<Venue> venues) {
        return new Event(
                new UUID(0, 1), 0, coin, Level.MOVE, Phase.BUILDING, Direction.UP,
                "headline", T0, T0, null, T0, null, null, 0.05, 0.059,
                priceChangePct, 18.0, null, 300, null, strength,
                venues, null, "https://example.com/chart", null, false);
    }

    @Test
    void rejectsNumbersThatAreNotFinite() {
        assertThrows(IllegalArgumentException.class,
                () -> event("XYZ", Double.NaN, 1.0, List.of(VENUE)));
        assertThrows(IllegalArgumentException.class,
                () -> event("XYZ", 18.0, Double.POSITIVE_INFINITY, List.of(VENUE)));
        assertThrows(IllegalArgumentException.class,
                () -> new Venue("binance", "XYZUSDT", 18.0, Double.NaN, "https://example.com"));
        assertThrows(IllegalArgumentException.class,
                () -> new Market(null, Double.NEGATIVE_INFINITY, null));
    }

    @Test
    void rejectsAMissingRequiredField() {
        assertThrows(NullPointerException.class, () -> event(null, 18.0, 1.0, List.of(VENUE)));
    }

    @Test
    void copiesTheVenueList() {
        var source = new ArrayList<>(List.of(VENUE));
        var event = event("XYZ", 18.0, 1.0, source);

        source.clear();

        assertEquals(List.of(VENUE), event.venues());
    }

    @Test
    void changesOnlyTheRevision() {
        var event = event("XYZ", 18.0, 1.0, List.of(VENUE));

        var revised = event.withRevision(7);

        assertEquals(7, revised.revision());
        assertEquals(event, revised.withRevision(0));
    }
}

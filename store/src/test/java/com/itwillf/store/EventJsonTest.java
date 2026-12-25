package com.itwillf.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.store.testing.EventSamples;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EventJsonTest {

    private static final UUID ID = new UUID(0, 1);
    private static final Instant T0 = Instant.parse("2026-12-25T10:00:00Z");

    @Test
    void writesLowercaseEnumsAndIsoTimes() {
        var json = EventJson.write(EventSamples.merged(ID, "XYZ", T0, T0.plusSeconds(60)));

        assertTrue(json.contains("\"endReason\":\"merged\""), json);
        assertTrue(json.contains("\"startedAt\":\"2026-12-25T10:00:00Z\""), json);
    }

    @Test
    void roundTrips() {
        var pump = EventSamples.pump(ID, "XYZ", Level.ALERT, Phase.PEAKING, T0, T0.plusSeconds(60));
        var merged = EventSamples.merged(ID, "XYZ", T0, T0.plusSeconds(60));

        assertEquals(pump, EventJson.readEvent(EventJson.write(pump)));
        assertEquals(merged, EventJson.readEvent(EventJson.write(merged)));
    }

    @Test
    void readsARecordFromAnotherVersion() {
        var sample = EventSamples.pump(ID, "XYZ", Level.MOVE, Phase.BUILDING, T0, T0);
        var written = EventJson.write(sample);
        var json = written.replace("\"dataInterrupted\":false", "\"addedLater\":1");
        assertTrue(json.contains("addedLater"), written);

        assertFalse(EventJson.readEvent(json).dataInterrupted());
    }
}

package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class WordingTest {

    private static final List<String> FORBIDDEN = List.of(
            "buy now", "sell now", "guaranteed", "will rise", "will fall", "signal", "opportunity",
            "target", "profit");

    @Test
    void priceUp() {
        assertEquals("🔺 Unusual buying on XYZ", Wording.headline(Direction.UP, 55.0, "XYZ"));
        assertEquals("🔺 Sharp rise on XYZ", Wording.headline(Direction.UP, 54.9, "XYZ"));
        assertEquals("🔺 Sharp rise on XYZ", Wording.headline(Direction.UP, null, "XYZ"));
    }

    @Test
    void priceDown() {
        assertEquals("🔻 Unusual selling on XYZ", Wording.headline(Direction.DOWN, 45.0, "XYZ"));
        assertEquals("🔻 Sharp drop on XYZ", Wording.headline(Direction.DOWN, 45.1, "XYZ"));
        assertEquals("🔻 Sharp drop on XYZ", Wording.headline(Direction.DOWN, null, "XYZ"));
    }

    @Test
    void volumeOnly() {
        for (Double share : new Double[] {55.0, 54.9, 0.0, null}) {
            assertEquals("🔹 Unusual volume on XYZ",
                    Wording.headline(Direction.NONE, share, "XYZ"));
        }
    }

    @Test
    void givesNoAdvice() {
        for (Direction direction : Direction.values()) {
            for (Double share : new Double[] {0.0, 50.0, 100.0, null}) {
                String text = Wording.headline(direction, share, "XYZ").toLowerCase(Locale.ROOT);
                FORBIDDEN.forEach(words -> assertFalse(text.contains(words), text));
            }
        }
    }
}

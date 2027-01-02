package com.itwillf.core.detect;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DetectionSettingsTest {

    private static final Window MINUTE = new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1.0);
    private static final BusyPeriods BUSY = new BusyPeriods(3, 60, 0.15, 2);

    @Test
    void aReplayCanLeaveOutWindowsAndTheConfirmation() {
        assertDoesNotThrow(() -> settings(List.of(MINUTE), 0, 6, 12));
    }

    @Test
    void windowsCannotBeChangedFromOutside() {
        List<Window> windows = new ArrayList<>(List.of(MINUTE));
        DetectionSettings settings = settings(windows, 2, 6, 12);
        windows.clear();

        assertEquals(List.of(MINUTE), settings.windows());
    }

    @Test
    void rejectsWindowsThatBarsCannotFill() {
        for (int seconds : new int[] {-60, 0, 5, 15, 70, 90, 360}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Window(seconds, 0.02, 0.008, 0.0035, 0.0035, 1.0), seconds + " s");
        }
    }

    @Test
    void rejectsAPercentageWrittenAsANumber() {
        assertThrows(IllegalArgumentException.class, () -> new Window(60, 2, 0.008, 0.0035, 0.0035, 1));
        assertThrows(IllegalArgumentException.class, () -> new Window(60, 0.02, 0.8, 35, 0.0035, 1));
        assertThrows(IllegalArgumentException.class, () -> new Window(60, 0.02, 0.8, 0.0035, 35, 1));
        assertThrows(IllegalArgumentException.class, () -> new BusyPeriods(3, 60, 15, 2));
    }

    @Test
    void rejectsWhatWouldSilenceOrFloodDetection() {
        assertThrows(IllegalArgumentException.class, () -> settings(List.of(), 2, 6, 12));
        assertThrows(IllegalArgumentException.class,
                () -> settings(List.of(MINUTE, MINUTE), 2, 6, 12));
        assertThrows(IllegalArgumentException.class, () -> settings(List.of(MINUTE), -1, 6, 12));
        assertThrows(IllegalArgumentException.class, () -> settings(List.of(MINUTE), 2, 0, 12));
        assertThrows(IllegalArgumentException.class, () -> settings(List.of(MINUTE), 2, 6, 5));
        assertThrows(IllegalArgumentException.class,
                () -> settings(List.of(MINUTE), 2, Double.NaN, 12));
    }

    @Test
    void aReplayOfBarsLeavesOutShorterWindowsAndTheConfirmation() {
        Window tens = new Window(10, 0.01, 0.004, 0.0015, 0.0015, 0.8);
        DetectionSettings settings = settings(List.of(tens, MINUTE), 2, 6, 12);

        assertEquals(settings(List.of(tens, MINUTE), 0, 6, 12), settings.forBars(10));
        assertEquals(settings(List.of(MINUTE), 0, 6, 12), settings.forBars(60));
        assertThrows(IllegalArgumentException.class,
                () -> settings(List.of(tens), 2, 6, 12).forBars(60));
    }

    private static DetectionSettings settings(List<Window> windows, int confirmSeconds,
                                              double pageBar, double alertBar) {
        return new DetectionSettings(windows, 250_000, 25_000, 10, 5, 0.6, 1, confirmSeconds,
                pageBar, alertBar, 0.5, 0.25, BUSY);
    }
}

package com.itwillf.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.core.detect.TestSettings;
import org.junit.jupiter.api.Test;

class AlertBarTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final long MINUTE_MS = 60_000;
    private static final double BAR = TestSettings.DEFAULT.alertBar();

    private final AlertBar bar = new AlertBar(TestSettings.DEFAULT);

    private void alerts(int count) {
        for (int i = 0; i < count; i++) {
            bar.add(T0);
        }
    }

    @Test
    void isNormalForTheFirstThree() {
        assertEquals(BAR, bar.current(T0));
        alerts(2);
        assertEquals(BAR, bar.current(T0));
    }

    @Test
    void risesWithEachFurtherAlert() {
        alerts(3);
        assertEquals(BAR * 1.15, bar.current(T0 + MINUTE_MS), 1e-9);
        alerts(1);
        assertEquals(BAR * 1.15 * 1.15, bar.current(T0 + MINUTE_MS), 1e-9);
    }

    @Test
    void twiceTheBarAlwaysPasses() {
        alerts(50);
        assertEquals(2 * BAR, bar.current(T0));
    }

    @Test
    void isNormalAgainAfterAnHour() {
        alerts(5);
        assertEquals(BAR * Math.pow(1.15, 3), bar.current(T0 + 59 * MINUTE_MS), 1e-9);
        assertEquals(BAR, bar.current(T0 + 61 * MINUTE_MS));
    }

    @Test
    void takesAlertsInAnyOrder() {
        bar.add(T0 + 30 * MINUTE_MS);
        bar.add(T0);
        bar.add(T0 + 20 * MINUTE_MS);

        assertEquals(BAR * 1.15, bar.current(T0 + 31 * MINUTE_MS), 1e-9);
        assertEquals(BAR, bar.current(T0 + 61 * MINUTE_MS));
    }
}

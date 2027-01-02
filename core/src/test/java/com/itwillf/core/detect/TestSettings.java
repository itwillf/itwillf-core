package com.itwillf.core.detect;

import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import java.util.List;

/** Settings for tests. Production has its own, so that tuning those changes no test. */
public final class TestSettings {

    public static final DetectionSettings DEFAULT = new DetectionSettings(
            List.of(new Window(10, 0.01, 0.004, 0.0015, 0.0015, 0.8),
                    new Window(30, 0.015, 0.006, 0.0025, 0.0025, 0.9),
                    new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1.0),
                    new Window(300, 0.03, 0.015, 0.007, 0.007, 1.0)),
            250_000, 25_000, 10, 5, 0.6, 1, 2, 6, 12, 0.5,
            new BusyPeriods(3, 60, 0.15, 2));

    private TestSettings() {
    }
}

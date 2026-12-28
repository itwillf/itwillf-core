package com.itwillf.core.event;

import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import java.util.ArrayList;
import java.util.List;

/** The strength that an alert needs, which rises while there are many. */
final class AlertBar {

    private static final long MINUTE_MS = 60_000;

    private final double normal;
    private final BusyPeriods busy;
    private final List<Long> alertsMs = new ArrayList<>();

    AlertBar(DetectionSettings settings) {
        normal = settings.alertBar();
        busy = settings.busyPeriods();
    }

    void add(long alertedAtMs) {
        alertsMs.add(alertedAtMs);
    }

    double current(long nowMs) {
        alertsMs.removeIf(alertedAt -> nowMs - alertedAt >= busy.minutes() * MINUTE_MS);
        int further = Math.max(0, alertsMs.size() + 1 - busy.alerts());
        return normal * Math.min(busy.alwaysPass(), Math.pow(1 + busy.raise(), further));
    }
}

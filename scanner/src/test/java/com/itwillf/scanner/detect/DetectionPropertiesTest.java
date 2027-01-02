package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.scanner.ScannerApplication;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

/** The whole app, without a database, reading its own application.yml. */
class DetectionPropertiesTest {

    @Test
    void readsEveryWindow() {
        DetectionSettings settings = settings();
        assertEquals(List.of(10, 30, 60, 300), settings.windows().stream().map(Window::seconds).toList());
    }

    @Test
    void theCommandLineReplacesSingleNumbers() {
        DetectionSettings usual = settings();
        DetectionSettings changed = settings("--itwillf.detection.page-bar=7",
                "--itwillf.detection.windows.30.factor=0.5", "--itwillf.detection.busy-periods.alerts=9");

        assertEquals(7, changed.pageBar());
        assertEquals(usual.alertBar(), changed.alertBar());
        assertEquals(0.5, changed.windows().get(1).factor());
        assertEquals(usual.windows().get(1).minMove(), changed.windows().get(1).minMove());
        assertEquals(usual.windows().get(3), changed.windows().get(3));
        assertEquals(9, changed.busyPeriods().alerts());
        assertEquals(usual.busyPeriods().minutes(), changed.busyPeriods().minutes());
    }

    @Test
    void anUnknownKeyFailsTheStart() {
        assertFails("page-baar", "--itwillf.detection.page-baar=7");
        assertFails("facto", "--itwillf.detection.windows.30.facto=7");
    }

    @Test
    void aMissingKeyFailsTheStart() {
        assertFails("itwillf.detection.page-bar is missing", "--itwillf.detection.page-bar=");
        assertFails("itwillf.detection.windows.120.min-move is missing",
                "--itwillf.detection.windows.120.factor=1");
        assertFails("itwillf.detection.windows.60.price-floor-leader is missing",
                "--itwillf.detection.windows.60.price-floor-leader=");
    }

    @Test
    void aSettingThatMakesNoSenseFailsTheStart() {
        assertFails("alertBar is below pageBar", "--itwillf.detection.alert-bar=1");
        assertFails("alertMove", "--itwillf.detection.alert-move=0");
        assertFails("page-bar", "--itwillf.detection.page-bar=high");
    }

    private static DetectionSettings settings(String... args) {
        try (var app = new SpringApplicationBuilder(ScannerApplication.class).web(WebApplicationType.NONE)
                .properties("itwillf.database-url=").run(args)) {
            return app.getBean(DetectionProperties.class).settings();
        }
    }

    private static void assertFails(String why, String... args) {
        Throwable failure = assertThrows(RuntimeException.class, () -> settings(args));
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains(why), messages.toString());
    }
}

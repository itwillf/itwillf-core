package com.itwillf.scanner.detect;

import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The detection settings as application.yml spells them; {@link DetectionSettings} explains them.
 * A key that is missing or unknown fails the start, because it is a number that somebody meant to
 * set. The windows are a map by seconds, so that one number of one window can be replaced from the
 * command line.
 */
@ConfigurationProperties(prefix = DetectionProperties.PREFIX, ignoreUnknownFields = false)
public record DetectionProperties(Map<Integer, WindowProperties> windows, Double minDayVolumeUsd,
                                  Double minWindowVolumeUsd, Integer minWindowTrades,
                                  Double minVolumeMultiple, Double volumeFloor, Double volumeFactor,
                                  Integer confirmSeconds, Double pageBar, Double alertBar, Double alertMove,
                                  Double secondExchangeBonus, BusyProperties busyPeriods) {

    static final String PREFIX = "itwillf.detection";

    public record WindowProperties(Double minMove, Double minMoveLeader, Double priceFloor,
                                   Double priceFloorLeader, Double factor) {
    }

    public record BusyProperties(Integer alerts, Integer minutes, Double raise, Double alwaysPass) {
    }

    /** Fails if a key is missing or the numbers make no sense. */
    public DetectionProperties {
        settings(windows, minDayVolumeUsd, minWindowVolumeUsd, minWindowTrades, minVolumeMultiple,
                volumeFloor, volumeFactor, confirmSeconds, pageBar, alertBar, alertMove, secondExchangeBonus,
                busyPeriods);
    }

    public DetectionSettings settings() {
        return settings(windows, minDayVolumeUsd, minWindowVolumeUsd, minWindowTrades, minVolumeMultiple,
                volumeFloor, volumeFactor, confirmSeconds, pageBar, alertBar, alertMove, secondExchangeBonus,
                busyPeriods);
    }

    private static DetectionSettings settings(
            Map<Integer, WindowProperties> windows, Double minDayVolumeUsd, Double minWindowVolumeUsd,
            Integer minWindowTrades, Double minVolumeMultiple, Double volumeFloor, Double volumeFactor,
            Integer confirmSeconds, Double pageBar, Double alertBar, Double alertMove,
            Double secondExchangeBonus,
            BusyProperties busy) {
        List<Window> byLength = new TreeMap<>(required(windows, "windows")).entrySet().stream()
                .map(window -> window(window.getKey(), window.getValue())).toList();
        required(busy, "busy-periods");
        return new DetectionSettings(byLength,
                required(minDayVolumeUsd, "min-day-volume-usd"),
                required(minWindowVolumeUsd, "min-window-volume-usd"),
                required(minWindowTrades, "min-window-trades"),
                required(minVolumeMultiple, "min-volume-multiple"),
                required(volumeFloor, "volume-floor"),
                required(volumeFactor, "volume-factor"),
                required(confirmSeconds, "confirm-seconds"),
                required(pageBar, "page-bar"),
                required(alertBar, "alert-bar"),
                required(alertMove, "alert-move"),
                required(secondExchangeBonus, "second-exchange-bonus"),
                new BusyPeriods(required(busy.alerts(), "busy-periods.alerts"),
                        required(busy.minutes(), "busy-periods.minutes"),
                        required(busy.raise(), "busy-periods.raise"),
                        required(busy.alwaysPass(), "busy-periods.always-pass")));
    }

    private static Window window(int seconds, WindowProperties window) {
        String name = "windows." + seconds;
        required(window, name);
        return new Window(seconds,
                required(window.minMove(), name + ".min-move"),
                required(window.minMoveLeader(), name + ".min-move-leader"),
                required(window.priceFloor(), name + ".price-floor"),
                required(window.priceFloorLeader(), name + ".price-floor-leader"),
                required(window.factor(), name + ".factor"));
    }

    private static <T> T required(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(PREFIX + "." + name + " is missing");
        }
        return value;
    }
}

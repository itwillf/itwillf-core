package com.itwillf.core.detect;

import java.util.List;

/**
 * Every number of the detection that is tuned. Moves, floors and raises are fractions: 0.01 is 1%.
 *
 * @param windows           the windows to evaluate, each length once
 * @param minDayVolumeUsd   what a pair must have traded in the past 24 hours
 * @param minWindowVolumeUsd what it must have traded in the window
 * @param minWindowTrades   and in how many trades
 * @param minVolumeMultiple how many times the usual volume a volume detection needs
 * @param volumeFloor       the least spread that a volume score is divided by
 * @param volumeFactor      scales a volume score to a price score, before the two are combined.
 *                          Volume counts by its logarithm, so that its scores are low otherwise
 * @param confirmSeconds    how much later a detection must still be true; 0 turns this off. Less
 *                          than 2 is only for replay from a single connection: live ones are up to
 *                          a second apart, which looks like a move until the later one catches up
 * @param pageBar           the strength from which an event is on the page
 * @param alertBar          the strength from which it is an alert
 * @param alertMove         the change since its start from which it is an alert too, however slowly
 *                          it came
 * @param secondExchangeBonus what share of the weaker strength is added if two exchanges see the same
 *                          move; 0 to 1
 */
public record DetectionSettings(List<Window> windows, double minDayVolumeUsd,
                                double minWindowVolumeUsd, int minWindowTrades,
                                double minVolumeMultiple, double volumeFloor, double volumeFactor,
                                int confirmSeconds, double pageBar, double alertBar, double alertMove,
                                double secondExchangeBonus, BusyPeriods busyPeriods) {

    public DetectionSettings {
        windows = List.copyOf(windows);
        require(!windows.isEmpty(), "no windows");
        require(windows.stream().mapToInt(Window::seconds).distinct().count() == windows.size(),
                "two windows of the same length");
        require(minDayVolumeUsd >= 0, "minDayVolumeUsd");
        require(minWindowVolumeUsd >= 0, "minWindowVolumeUsd");
        require(minWindowTrades >= 0, "minWindowTrades");
        require(minVolumeMultiple > 0, "minVolumeMultiple");
        require(volumeFloor > 0, "volumeFloor");
        require(volumeFactor > 0, "volumeFactor");
        require(confirmSeconds >= 0, "confirmSeconds");
        require(pageBar > 0, "pageBar");
        require(alertBar >= pageBar, "alertBar is below pageBar");
        require(alertMove > 0, "alertMove");
        require(secondExchangeBonus >= 0 && secondExchangeBonus <= 1, "secondExchangeBonus");
        require(busyPeriods != null, "no busyPeriods");
    }

    /**
     * For a replay of bars of this length: without the windows that they cannot fill, and without
     * the confirmation, since a bar is played as a single second.
     */
    public DetectionSettings forBars(int barSeconds) {
        return new DetectionSettings(
                windows.stream().filter(window -> window.seconds() >= barSeconds).toList(),
                minDayVolumeUsd, minWindowVolumeUsd, minWindowTrades, minVolumeMultiple,
                volumeFloor, volumeFactor, 0, pageBar, alertBar, alertMove,
                secondExchangeBonus, busyPeriods);
    }

    /**
     * @param seconds       10 to 50 in steps of 10, or 60 to 300 in steps of 60
     * @param minMove       the least change that counts as a price detection
     * @param minMoveLeader the same for BTC and ETH
     * @param priceFloor    the least spread that a price score is divided by
     * @param priceFloorLeader the same for BTC and ETH
     * @param factor        scales the strength, since short windows get many more chances
     */
    public record Window(int seconds, double minMove, double minMoveLeader, double priceFloor,
                         double priceFloorLeader, double factor) {

        public Window {
            require(seconds > 0 && seconds <= 300 && seconds % (seconds < 60 ? 10 : 60) == 0,
                    "a window of " + seconds + " s");
            requireFraction(minMove, "minMove");
            requireFraction(minMoveLeader, "minMoveLeader");
            requireFraction(priceFloor, "priceFloor");
            requireFraction(priceFloorLeader, "priceFloorLeader");
            require(factor > 0, "factor");
        }
    }

    /**
     * How the alert bar rises when there are many alerts.
     *
     * @param alerts     how many alerts are normal
     * @param minutes    in this time
     * @param raise      by how much each further one raises the bar
     * @param alwaysPass how many times the normal bar always passes
     */
    public record BusyPeriods(int alerts, int minutes, double raise, double alwaysPass) {

        public BusyPeriods {
            require(alerts >= 0, "alerts");
            require(minutes > 0, "minutes");
            require(raise >= 0 && raise < 1, "raise is not a fraction");
            require(alwaysPass >= 1, "alwaysPass");
        }
    }

    private static void requireFraction(double value, String name) {
        require(value > 0 && value < 1, name + " is not a fraction");
    }

    private static void require(boolean valid, String problem) {
        if (!valid) {
            throw new IllegalArgumentException("detection settings: " + problem);
        }
    }
}

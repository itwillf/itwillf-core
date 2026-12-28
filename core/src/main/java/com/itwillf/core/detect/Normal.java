package com.itwillf.core.detect;

/**
 * What is usual for one pair in windows of one length.
 *
 * @param priceSpread  usual size of a change, as a fraction: 0.004 is 0.4%
 * @param usualVolume  mean volume of a window, in the quote currency
 * @param typicalLog   median of ln(volume ÷ usualVolume), each floored at ln 0.1
 * @param volumeSpread spread of the same
 */
public record Normal(double priceSpread, double usualVolume, double typicalLog,
                     double volumeSpread) {

    private static final double OWN_AFTER_HOURS = 24;

    /**
     * Shifts from what is typical to the pair's own over its first 24 hours. The usual volume is
     * always the pair's own, since volumes of different pairs cannot be compared.
     */
    static Normal blend(Normal typical, Normal own, double ageHours) {
        double share = Math.clamp(ageHours / OWN_AFTER_HOURS, 0.0, 1.0);
        return new Normal(
                mix(typical.priceSpread, own.priceSpread, share),
                own.usualVolume,
                mix(typical.typicalLog, own.typicalLog, share),
                mix(typical.volumeSpread, own.volumeSpread, share));
    }

    private static double mix(double typical, double own, double ownShare) {
        return typical * (1 - ownShare) + own * ownShare;
    }
}

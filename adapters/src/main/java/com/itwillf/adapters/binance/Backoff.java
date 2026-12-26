package com.itwillf.adapters.binance;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** Growing delays between attempts: doubled each time, and each up to half shorter or longer. */
final class Backoff {

    private final Duration min;
    private final Duration max;
    private Duration delay;

    Backoff(Duration min, Duration max) {
        this.min = min;
        this.max = max;
        this.delay = min;
    }

    Duration next() {
        long nanos = Math.round(delay.toNanos() * ThreadLocalRandom.current().nextDouble(0.5, 1.5));
        Duration doubled = delay.multipliedBy(2);
        delay = doubled.compareTo(max) < 0 ? doubled : max;
        return Duration.ofNanos(nanos);
    }

    void reset() {
        delay = min;
    }
}

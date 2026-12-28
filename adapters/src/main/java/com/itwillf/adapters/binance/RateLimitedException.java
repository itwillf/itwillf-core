package com.itwillf.adapters.binance;

import java.io.IOException;
import java.time.Duration;

/** Binance refused a request and said, or implied, how long to stay away. */
final class RateLimitedException extends IOException {

    private final Duration retryAfter;

    RateLimitedException(int status, Duration retryAfter) {
        super("Binance rate limit, status " + status + ", retry after " + retryAfter.toSeconds() + " s");
        this.retryAfter = retryAfter;
    }

    Duration retryAfter() {
        return retryAfter;
    }
}

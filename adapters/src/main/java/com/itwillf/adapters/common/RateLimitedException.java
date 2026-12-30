package com.itwillf.adapters.common;

import java.io.IOException;
import java.time.Duration;

/** An exchange refused a request and said, or implied, how long to stay away. */
public final class RateLimitedException extends IOException {

    private final Duration retryAfter;

    public RateLimitedException(String exchange, int status, Duration retryAfter) {
        super(exchange + " rate limit, status " + status + ", retry after " + retryAfter.toSeconds() + " s");
        this.retryAfter = retryAfter;
    }

    public Duration retryAfter() {
        return retryAfter;
    }
}

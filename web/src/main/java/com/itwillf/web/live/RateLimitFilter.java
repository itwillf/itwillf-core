package com.itwillf.web.live;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

/**
 * A token bucket per address: a burst of 40 requests, then 10 a second. Beyond that the answer is
 * 429. The limits are generous because mobile networks put many people behind one address.
 */
final class RateLimitFilter extends HttpFilter {

    private static final int BURST = 40;
    private static final Duration REFILL_PER_TOKEN = Duration.ofMillis(100);
    private static final Duration FULL = REFILL_PER_TOKEN.multipliedBy(BURST);
    /** An address this long without a request is forgotten; its bucket was full long before. */
    private static final Duration IDLE_LIMIT = Duration.ofMinutes(10);
    private static final int MAX_TRACKED = 100_000;

    /** A bucket holds the refill time not yet spent, so a token is 100 ms of it. */
    private static final class Bucket {
        private Duration credit = FULL;
        private long seenAt;

        Bucket(long now) {
            seenAt = now;
        }
    }

    private final Clock clock;
    /** In access order, so the longest idle address comes first. Guarded by itself. */
    private final LinkedHashMap<String, Bucket> buckets = new LinkedHashMap<>(16, 0.75f, true);

    RateLimitFilter(Clock clock) {
        this.clock = clock;
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (allow(address(request))) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    /** How many addresses are remembered. */
    int tracked() {
        synchronized (buckets) {
            forgetIdle(clock.millis());
            return buckets.size();
        }
    }

    private boolean allow(String address) {
        synchronized (buckets) {
            long now = clock.millis();
            forgetIdle(now);
            Bucket bucket = buckets.get(address); // moves it to the end
            if (bucket == null) {
                if (buckets.size() >= MAX_TRACKED) {
                    buckets.pollFirstEntry();
                }
                bucket = new Bucket(now);
                buckets.put(address, bucket);
            }
            // Never negative: the clock may step back.
            Duration refilled = bucket.credit.plusMillis(Math.max(0, now - bucket.seenAt));
            bucket.credit = refilled.compareTo(FULL) > 0 ? FULL : refilled;
            bucket.seenAt = now;
            if (bucket.credit.compareTo(REFILL_PER_TOKEN) < 0) {
                return false;
            }
            bucket.credit = bucket.credit.minus(REFILL_PER_TOKEN);
            return true;
        }
    }

    /** Looks only at the longest idle, so a request never pays for scanning the whole map. */
    private void forgetIdle(long now) {
        Iterator<Bucket> longestIdleFirst = buckets.values().iterator();
        while (longestIdleFirst.hasNext() && now - longestIdleFirst.next().seenAt >= IDLE_LIMIT.toMillis()) {
            longestIdleFirst.remove();
        }
    }

    /** Fly's proxy names the client in {@code Fly-Client-IP}; without it, the caller is the client. */
    private static String address(HttpServletRequest request) {
        String fromProxy = request.getHeader("Fly-Client-IP");
        return fromProxy == null || fromProxy.isBlank() ? request.getRemoteAddr() : fromProxy;
    }
}

package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {

    private final TestClock clock = new TestClock();
    private final RateLimitFilter filter = new RateLimitFilter(clock);

    @Test
    void allowsABurstOf40ThenAnswers429() {
        assertThat(passed("10.0.0.1", 40)).isEqualTo(40);

        var chain = new MockFilterChain();
        var response = send("10.0.0.1", null, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getContentAsByteArray()).isEmpty();
    }

    @Test
    void refillsTenPerSecond() {
        passed("10.0.0.1", 41);

        clock.advance(Duration.ofSeconds(1));

        assertThat(passed("10.0.0.1", 10)).isEqualTo(10);
        assertThat(passed("10.0.0.1", 1)).isZero();
    }

    @Test
    void keepsPartOfATokenBetweenRequests() {
        passed("10.0.0.1", 40);

        clock.advance(Duration.ofMillis(60));
        assertThat(passed("10.0.0.1", 1)).isZero();
        clock.advance(Duration.ofMillis(40));
        assertThat(passed("10.0.0.1", 1)).isEqualTo(1);
    }

    @Test
    void neverHoldsMoreThanABurst() {
        passed("10.0.0.1", 1);

        clock.advance(Duration.ofMinutes(5));

        assertThat(passed("10.0.0.1", 100)).isEqualTo(40);
    }

    @Test
    void keepsRefillingAfterTheClockStepsBack() {
        passed("10.0.0.1", 40);

        clock.advance(Duration.ofHours(-1));
        assertThat(passed("10.0.0.1", 1)).isZero();
        clock.advance(Duration.ofSeconds(1));

        assertThat(passed("10.0.0.1", 100)).isEqualTo(10);
    }

    @Test
    void countsAddressesSeparately() {
        passed("10.0.0.1", 41);

        assertThat(passed("10.0.0.2", 40)).isEqualTo(40);
    }

    @Test
    void usesFlyClientIpWhenPresent() {
        for (int i = 0; i < 40; i++) {
            send("10.0.0.1", "203.0.113.1", new MockFilterChain());
        }

        assertThat(send("10.0.0.1", "203.0.113.1", new MockFilterChain()).getStatus()).isEqualTo(429);
        assertThat(send("10.0.0.1", "203.0.113.2", new MockFilterChain()).getStatus()).isEqualTo(200);
        // The same client through another of the proxy's addresses is still the same client.
        assertThat(send("10.0.0.9", "203.0.113.1", new MockFilterChain()).getStatus()).isEqualTo(429);
        assertThat(passed("10.0.0.1", 40)).isEqualTo(40);
    }

    @Test
    void forgetsIdleAddresses() {
        passed("10.0.0.1", 1);
        clock.advance(Duration.ofMinutes(5));
        passed("10.0.0.2", 1);

        clock.advance(Duration.ofMinutes(5).minusMillis(1));
        assertThat(filter.tracked()).isEqualTo(2);
        clock.advance(Duration.ofMillis(1));
        assertThat(filter.tracked()).isEqualTo(1);
        clock.advance(Duration.ofMinutes(5));
        assertThat(filter.tracked()).isZero();
    }

    @Test
    void neverTracksMoreThan100_000Addresses() {
        passed("first", 40);
        passed("second", 40);
        for (int i = 0; i < 99_998; i++) {
            passed("a" + i, 1);
        }
        passed("first", 1); // refused, but no longer the longest idle

        passed("one-too-many", 1);

        assertThat(filter.tracked()).isEqualTo(100_000);
        assertThat(passed("first", 1)).isZero();
        assertThat(passed("second", 40)).isEqualTo(40); // forgotten, so it starts afresh
    }

    @Test
    void letsNoMoreThanTheBurstThroughFromManyThreads() throws Exception {
        int threads = 16;
        List<AtomicInteger> passes = List.of(
                new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
        var go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> running = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                running.add(executor.submit(() -> {
                    go.await();
                    for (int i = 0; i < 1_000; i++) {
                        int address = i % passes.size();
                        passes.get(address).addAndGet(passed("10.0.1." + address, 1));
                    }
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> thread : running) {
                thread.get();
            }
        }

        assertThat(passes).extracting(AtomicInteger::get).containsOnly(40);
        assertThat(filter.tracked()).isEqualTo(passes.size());
    }

    /** How many of {@code count} requests from the remote address get through. */
    private int passed(String remoteAddress, int count) {
        int passed = 0;
        for (int i = 0; i < count; i++) {
            var chain = new MockFilterChain();
            send(remoteAddress, null, chain);
            if (chain.getRequest() != null) {
                passed++;
            }
        }
        return passed;
    }

    private MockHttpServletResponse send(String remoteAddress, String flyClientIp, MockFilterChain chain) {
        var request = new MockHttpServletRequest("GET", "/api/status");
        request.setRemoteAddr(remoteAddress);
        if (flyClientIp != null) {
            request.addHeader("Fly-Client-IP", flyClientIp);
        }
        var response = new MockHttpServletResponse();
        try {
            filter.doFilter(request, response, chain);
        } catch (IOException | ServletException e) {
            throw new IllegalStateException(e);
        }
        return response;
    }

    /** Stands still until moved. */
    private static final class TestClock extends Clock {

        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}

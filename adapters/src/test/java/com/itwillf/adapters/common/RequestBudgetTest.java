package com.itwillf.adapters.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RequestBudgetTest {

    private static final long MINUTE = Duration.ofMinutes(1).toNanos();

    /** Close to the end of the range, because a nanoTime may wrap around. */
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - MINUTE / 2);
    private final RequestBudget budget = new RequestBudget(10, clock::get);
    private final List<String> passed = new CopyOnWriteArrayList<>();
    private final AtomicReference<Throwable> failed = new AtomicReference<>();

    @AfterEach
    void close() {
        budget.close();
    }

    private void advance(Duration time) {
        clock.addAndGet(time.toNanos());
    }

    private Thread taker(String name, int weight) {
        Thread thread = new Thread(() -> {
            try {
                budget.take(weight);
                passed.add(name);
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void assertWaits(Thread thread) throws InterruptedException {
        thread.join(300);
        assertEquals(true, thread.isAlive());
    }

    private void assertPasses(Thread thread) throws InterruptedException {
        thread.join(5_000);
        assertFalse(thread.isAlive());
        assertEquals(null, failed.get());
    }

    private void takeAll() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 5; i++) {
                budget.take(2);
            }
        });
    }

    @Test
    void holdsTheSixthTakeUntilTheFirstIsAMinuteOld() throws Exception {
        takeAll();

        Thread sixth = taker("sixth", 2);
        assertWaits(sixth);
        advance(Duration.ofMinutes(1).minusNanos(1));
        assertWaits(sixth);
        advance(Duration.ofNanos(1));
        assertPasses(sixth);
    }

    @Test
    void aBlockHoldsUpAllTakes() throws Exception {
        budget.blockedFor(Duration.ofSeconds(30));
        budget.blockedFor(Duration.ofSeconds(1)); // Does not shorten the first.

        Thread one = taker("one", 2);
        Thread two = taker("two", 2);
        advance(Duration.ofSeconds(29));
        assertWaits(one);
        assertWaits(two);
        advance(Duration.ofSeconds(1));
        assertPasses(one);
        assertPasses(two);
    }

    @Test
    void aLargeTakeIsNotOvertaken() throws Exception {
        takeAll();
        Thread large = taker("large", 10);
        assertWaits(large);
        Thread small = taker("small", 2);

        advance(Duration.ofMinutes(1));
        assertPasses(large);
        assertWaits(small);
        assertEquals(List.of("large"), passed);
    }

    @Test
    void anInterruptedTakeLeavesTheQueue() throws Exception {
        takeAll();
        Thread large = taker("large", 10);
        assertWaits(large);
        large.interrupt();
        large.join(5_000);
        assertEquals(InterruptedException.class, failed.getAndSet(null).getClass());

        advance(Duration.ofMinutes(1));
        assertPasses(taker("small", 2));
    }

    @Test
    void closeEndsEveryWait() throws Exception {
        takeAll();
        Thread waiting = taker("waiting", 2);
        assertWaits(waiting);

        budget.close();

        waiting.join(5_000);
        assertEquals(InterruptedException.class, failed.get().getClass());
        assertThrows(InterruptedException.class, () -> budget.take(2));
    }

    @Test
    void holdsWhatIsTooMuchForFiveSeconds() throws Exception {
        RequestBudget narrow = new RequestBudget(10, 4, clock::get);
        narrow.take(3);
        advance(Duration.ofSeconds(1));
        narrow.take(1);

        Thread next = new Thread(() -> {
            try {
                narrow.take(3);
            } catch (Throwable e) {
                failed.set(e);
            }
        });
        next.start();
        assertWaits(next);
        advance(Duration.ofSeconds(4).minusNanos(1));
        assertWaits(next);
        advance(Duration.ofNanos(1));
        assertPasses(next);
        assertThrows(IllegalArgumentException.class, () -> narrow.take(5));
        narrow.close();
    }

    @Test
    void refusesMoreThanAMinuteHolds() {
        assertThrows(IllegalArgumentException.class, () -> budget.take(11));
    }
}

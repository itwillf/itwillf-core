package com.itwillf.scanner.detect;

import static com.itwillf.scanner.detect.EventPublisherTest.event;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.Database;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Two scanners on one database, whose clock the test sets. They look at each other every 50 ms. */
@ExtendWith(OutputCaptureExtension.class)
class TakeoverTest {

    private static final Instant START = Instant.parse("2026-12-28T10:00:00Z");
    private static final UUID A = new UUID(0, 1);
    private static final UUID B = new UUID(0, 2);

    private final HikariDataSource pool = Database.open(TestDatabase.freshUrl(), 2);
    private final EventStore store = new EventStore(pool);
    private final SetClock clock = new SetClock();
    private final EventPublisher old = publisher();
    private final EventPublisher young = publisher();
    private volatile boolean youngBeats = true;

    private EventPublisher publisher() {
        return new EventPublisher(new Takeover("binance", store, clock), Duration.ofMillis(50));
    }

    @AfterEach
    void close() {
        young.close();
        old.close();
        pool.close();
    }

    private void startBoth() {
        old.start(() -> Optional.of(status(1)));
        old.begin();
        awaitPairs(1);
        young.start(() -> youngBeats ? Optional.of(status(2)) : Optional.empty());
        young.begin();
        awaitPairs(2);
    }

    @Test
    void theOlderScannerStopsPublishing(CapturedOutput output) throws InterruptedException {
        startBoth();
        old.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        Thread.sleep(1_000);

        assertEquals(List.of(), store.latest(50));
        assertEquals(2, pairs());
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("newer scanner")).count());
        assertEquals(0, output.getAll().lines()
                .filter(line -> line.contains("WARN") || line.contains("ERROR")).count(), output.getAll());
        young.changed(event(B, "XYZ", Level.MOVE, Phase.BUILDING, 0));
        FakeBinance.await("the event", () -> store.latest(50).size() == 1);
    }

    @Test
    void theOlderScannerTakesOverAgainAfterTwoMinutes() throws InterruptedException {
        startBoth();
        FakeBinance.await("replacement", () -> !old.isPublishing());
        young.changed(event(B, "XYZ", Level.MOVE, Phase.BUILDING, 0));
        FakeBinance.await("the event", () -> store.latest(50).size() == 1);
        old.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        youngBeats = false;
        Thread.sleep(200);

        clock.now = START.plusSeconds(120);
        Thread.sleep(500);
        assertEquals(2, pairs());
        assertEquals(1, store.latest(50).size());

        clock.now = START.plusMillis(120_001);
        awaitPairs(1);
        FakeBinance.await("the older one's event", () -> store.latest(50).size() == 2);
        assertEquals(Phase.BUILDING, stored(A).phase());
        // The older scanner knows nothing of this one, so it would stay open for ever.
        assertEquals(EndReason.DATA_LOST, stored(B).endReason());
    }

    /** Its own heartbeat is old as well if the database was down. */
    @Test
    void theNewerScannerHasTimeForItsFirstHeartbeat() throws InterruptedException {
        youngBeats = false;
        old.start(() -> Optional.of(status(1)));
        old.begin();
        awaitPairs(1);
        clock.now = START.plusSeconds(500);
        young.start(Optional::empty);
        young.begin();
        FakeBinance.await("replacement", () -> !old.isPublishing());
        Thread.sleep(300);
        assertEquals(false, old.isPublishing());

        clock.now = START.plusSeconds(621);
        FakeBinance.await("the older one", old::isPublishing);
    }

    @Test
    void endsWhatItCannotGoOnWith() {
        try (var before = publisher()) {
            before.start(Optional::empty);
            before.begin();
            before.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
            before.changed(event(B, "XYZ", Level.MOVE, Phase.BUILDING, 0));
        }
        var publisher = store.claim();
        publisher.publish(List.of(stored(B))); // without a memory

        clock.now = START.plusSeconds(60);
        var resumed = young.begin();

        assertEquals(List.of(A), resumed.stream().map(tracked -> tracked.event().id()).toList());
        assertEquals(Phase.BUILDING, stored(A).phase());
        assertEquals(EndReason.DATA_LOST, stored(B).endReason());
        assertEquals(clock.now, stored(B).endedAt());
    }

    private ScannerStatus status(int pairs) {
        return new ScannerStatus(clock.now, pairs, List.of());
    }

    private void awaitPairs(int pairs) {
        FakeBinance.await("status of " + pairs, () -> pairs() == pairs);
    }

    private int pairs() {
        return store.statusJson()
                .map(json -> EventJson.mapper().readValue(json, ScannerStatus.class).pairCount()).orElse(0);
    }

    private Event stored(UUID id) {
        return store.latest(50).stream().filter(event -> event.id().equals(id))
                .map(event -> EventJson.readEvent(event.json())).findFirst().orElseThrow();
    }

    private static final class SetClock extends Clock {

        volatile Instant now = START;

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

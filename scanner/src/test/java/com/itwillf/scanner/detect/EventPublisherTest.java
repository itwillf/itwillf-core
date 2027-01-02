package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.Database;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class EventPublisherTest {

    private static final Instant START = Instant.parse("2026-12-28T10:00:00Z");
    private static final UUID A = new UUID(0, 1);

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 1);
    private final EventStore store = new EventStore(pool);
    private EventPublisher publisher;

    @BeforeEach
    void create() {
        publisher = new EventPublisher(new Takeover(store, Set.of("binance"), Clock.systemUTC()), new PageFeed(store));
        publisher.start(Optional::empty);
    }

    @AfterEach
    void close() {
        publisher.close();
        pool.close();
    }

    @Test
    void anOutageLeavesTheLastStateOnly(CapturedOutput output) throws InterruptedException {
        publisher.begin();
        TestDatabase.cutOff(url);
        for (int i = 1; i <= 100; i++) {
            publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, i));
        }
        FakeBinance.await("failure", () -> output.getAll().contains("Cannot publish"));
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.PEAKING, 101));
        assertEquals(1, publisher.waiting());
        Thread.sleep(2_500);
        TestDatabase.restore(url);

        FakeBinance.await("the event", () -> publisher.waiting() == 0);
        Event stored = stored(A);
        assertEquals(Phase.PEAKING, stored.phase());
        assertEquals(START.plusSeconds(101), stored.updatedAt());
        assertEquals(1, stored.revision());
        assertEquals(1, store.resumable(START).size());
        FakeBinance.await("good news", () -> output.getAll().contains("Publishing events again"));
        assertEquals(1, count(output, "Cannot publish"));
        // Not the address. Testcontainers and Flyway name it as well, but only in tests.
        assertEquals(List.of(), output.getAll().lines().filter(line -> line.contains("scanner.detect")
                && line.contains("localhost")).toList());
    }

    /** As after a failover, when the server that the pool still talks to only answers reads. */
    @Test
    void aReadOnlyServerKeepsTheLastState(CapturedOutput output) throws InterruptedException {
        publisher.begin();
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        FakeBinance.await("the event", () -> publisher.waiting() == 0);
        TestDatabase.readOnly(url, true);
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.OVER, 1));
        FakeBinance.await("failure", () -> output.getAll().contains("Cannot publish"));
        Thread.sleep(1_500);
        assertEquals(1, publisher.waiting());

        TestDatabase.readOnly(url, false);

        FakeBinance.await("the end of the event", () -> stored(A).phase() == Phase.OVER);
        assertEquals(0, publisher.waiting());
    }

    @Test
    void heartbeatsThatArriveDoNotHideThatEventsFail(CapturedOutput output) throws Exception {
        assertOneLineEach(output, "event", "Cannot publish events", "Publishing events again", () -> {
            publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
            Thread.sleep(3_000);
        });
    }

    @Test
    void eventsThatArriveDoNotHideThatHeartbeatsFail(CapturedOutput output) throws Exception {
        assertOneLineEach(output, "scanner_status", "Cannot send heartbeats", "Sending heartbeats again", () -> {
            for (int i = 0; i < 6; i++) {
                publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, i));
                Thread.sleep(500);
            }
        });
    }

    private interface Doing {
        void run() throws InterruptedException;
    }

    /** While this table takes nothing, as if the disk were full, and once it does again. */
    private void assertOneLineEach(CapturedOutput output, String table, String bad, String good, Doing meanwhile)
            throws Exception {
        publisher.close();
        publisher = new EventPublisher(new Takeover(store, Set.of("binance"), Clock.systemUTC()), new PageFeed(store),
                Duration.ofMillis(50));
        execute("create function refuse() returns trigger language plpgsql as"
                + " $$ begin raise exception 'made up' using errcode = '53100'; end $$");
        execute("create trigger refuse before insert on " + table + " execute function refuse()");
        publisher.start(() -> Optional.of(new ScannerStatus(START, 7, List.of())));
        publisher.begin();
        meanwhile.run();
        assertEquals(1, count(output, bad), output.getAll());
        assertEquals(0, count(output, "again"), output.getAll());

        execute("drop trigger refuse on " + table);

        FakeBinance.await("good news", () -> count(output, good) == 1);
        assertEquals(1, count(output, "Cannot"), output.getAll());
        assertEquals(1, count(output, "again"), output.getAll());
    }

    private void execute(String sql) throws SQLException {
        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    void aPhaseChangeIsStoredWithinHalfASecond() throws InterruptedException {
        publisher.begin();
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        FakeBinance.await("the event", () -> !store.latest(1).isEmpty());
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 1));
        Thread.sleep(20);
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.PEAKING, 2));
        long changedAt = System.nanoTime();

        FakeBinance.await("the phase", () -> stored(A).phase() == Phase.PEAKING);
        long tookMs = (System.nanoTime() - changedAt) / 1_000_000;
        assertTrue(tookMs < 500, tookMs + " ms");
    }

    /** PostgreSQL stores no zero characters. */
    @Test
    void anEventThatTheDatabaseRejectsHarmsNoOther(CapturedOutput output) {
        assertOnlyThisOneIsDropped(event(A, "A\u0000C", Level.MOVE, Phase.BUILDING, 0), output);
    }

    @Test
    void anEventThatCannotBeWrittenDownHarmsNoOther(CapturedOutput output) {
        TrackedEvent good = event(A, "ABC", Level.MOVE, Phase.BUILDING, 0);
        // There is no such date in any time zone's calendar.
        assertOnlyThisOneIsDropped(new TrackedEvent(EventSamples.pump(A, "ABC", Level.MOVE, Phase.BUILDING,
                START, Instant.MAX), good.memory()), output);
    }

    private void assertOnlyThisOneIsDropped(TrackedEvent bad, CapturedOutput output) {
        publisher.close();
        publisher = new EventPublisher(new Takeover(store, Set.of("binance"), Clock.systemUTC()), new PageFeed(store),
                Duration.ofSeconds(30));
        // All in one batch, and the bad one in the middle.
        for (int i = 0; i < 10; i++) {
            publisher.changed(event(new UUID(1, i), "C" + i, Level.MOVE, Phase.BUILDING, i));
        }
        publisher.changed(bad);
        for (int i = 10; i < 20; i++) {
            publisher.changed(event(new UUID(1, i), "C" + i, Level.MOVE, Phase.BUILDING, i));
        }
        publisher.start(() -> Optional.of(new ScannerStatus(START, 7, List.of())));
        publisher.begin();

        FakeBinance.await("the other events", () -> store.latest(50).size() == 20);
        FakeBinance.await("a heartbeat, on time", () -> store.statusJson().isPresent());
        assertEquals(0, publisher.waiting());

        // It fails again with every change, but that is no news.
        publisher.changed(bad);
        publisher.changed(event(new UUID(1, 0), "C0", Level.MOVE, Phase.PEAKING, 30));
        FakeBinance.await("the next change", () -> stored(new UUID(1, 0)).phase() == Phase.PEAKING);
        FakeBinance.await("the end of it", () -> publisher.waiting() == 0);
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("WARN")
                && line.contains(A.toString())).count(), output.getAll());
        assertEquals(0, count(output, "Cannot publish"));
        assertEquals(0, count(output, "ERROR"));
    }

    @Test
    void aHeartbeatThatFailsHoldsUpNoEvent(CapturedOutput output) {
        publisher.close();
        publisher = new EventPublisher(new Takeover(store, Set.of("binance"), Clock.systemUTC()), new PageFeed(store),
                Duration.ofMillis(50));
        publisher.start(() -> {
            throw new IllegalStateException("made up by the test");
        });
        publisher.begin();
        FakeBinance.await("failure", () -> output.getAll().contains("made up by the test"));
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));

        FakeBinance.await("the event", () -> !store.latest(1).isEmpty());
    }

    @Test
    void linksWaitForTheDatabase(CapturedOutput output) throws InterruptedException {
        publisher.joined(link("ABC"));
        publisher.joined(link("ABC"));
        Thread.sleep(500);
        assertEquals(List.of(), store.coinLinks(), "it has not taken over");

        publisher.begin();
        FakeBinance.await("the link", () -> store.coinLinks().equals(List.of(link("ABC"))));
        TestDatabase.cutOff(url);
        publisher.joined(link("X\nZ"));
        FakeBinance.await("failure", () -> output.getAll().contains("Cannot store which coins are the same"));
        TestDatabase.restore(url);

        FakeBinance.await("both links", () -> store.coinLinks().size() == 2);
        FakeBinance.await("good news", () -> output.getAll().contains("Storing which coins are the same again"));
        assertEquals(1, count(output, "ABC is the same coin on binance and bybit"));
        assertEquals(1, count(output, "X?Z is the same coin on binance and bybit"));
    }

    @Test
    void whatIsStoredAlreadyIsNotStoredAgain() {
        store.claim().link(link("ABC"));
        CoinLink later = new CoinLink("ABC", "binance", "bybit", START.plusSeconds(600), 2, 2);
        publisher.joined(later);
        publisher.joined(link("XYZ"));

        assertEquals(List.of(link("ABC")), publisher.begin().links());
        FakeBinance.await("the new link", () -> store.coinLinks().size() == 2);
        assertEquals(List.of(link("ABC"), link("XYZ")), store.coinLinks());
    }

    @Test
    void warnsOnceIfTooManyLinksWait(CapturedOutput output) {
        for (int i = 0; i < 10_003; i++) {
            publisher.joined(link("C" + i));
        }
        assertEquals(1, count(output, "Too many joined coins wait"));
        assertEquals(0, count(output, "C10000 is the same coin"));
    }

    /** PostgreSQL stores no zero characters. */
    @Test
    void aLinkThatTheDatabaseRejectsHarmsNoOther(CapturedOutput output) {
        publisher.joined(link("A\u0000C"));
        publisher.joined(link("XYZ"));
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        publisher.begin();

        FakeBinance.await("the good link", () -> store.coinLinks().equals(List.of(link("XYZ"))));
        FakeBinance.await("the event", () -> store.latest(1).size() == 1);
        assertEquals(1, count(output, "Cannot store that A?C is one coin"));
    }

    @Test
    void closingPublishesWhatWaits() {
        publisher.begin();
        for (int i = 0; i < 20; i++) {
            publisher.changed(event(new UUID(1, i), "C" + i, Level.MOVE, Phase.BUILDING, i));
        }
        publisher.close();

        assertEquals(20, store.latest(50).size());
    }

    @Test
    void closingDoesNotWaitLongForADatabaseThatIsDown(CapturedOutput output) {
        publisher.begin();
        TestDatabase.cutOff(url);
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        long startedAt = System.nanoTime();
        publisher.close();

        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(tookMs >= 2_900 && tookMs < 4_000, tookMs + " ms");
        assertTrue(output.getAll().contains("1 events not published"), output.getAll());
    }

    @Test
    void publishesNothingBeforeItHasTakenOver() throws InterruptedException {
        publisher.changed(event(A, "ABC", Level.MOVE, Phase.BUILDING, 0));
        Thread.sleep(500);
        assertEquals(List.of(), store.latest(50));

        publisher.begin();
        FakeBinance.await("the event", () -> !store.latest(1).isEmpty());
    }

    @Test
    void oneLineWhenAnEventOpensBecomesAnAlertAndEnds(CapturedOutput output) {
        publisher.changed(event(A, "A\nB", Level.MOVE, Phase.BUILDING, 0));
        publisher.changed(event(A, "A\nB", Level.MOVE, Phase.PEAKING, 1));
        publisher.changed(event(A, "A\nB", Level.ALERT, Phase.PEAKING, 2));
        publisher.changed(event(A, "A\nB", Level.ALERT, Phase.FADING, 3));
        publisher.changed(event(A, "A\nB", Level.ALERT, Phase.OVER, 4));

        List<String> lines = output.getAll().lines().filter(line -> line.contains(A.toString())).toList();
        assertEquals(3, lines.size(), output.getAll());
        assertTrue(lines.stream().allMatch(line -> line.contains("A?B")), lines.toString());
        assertTrue(lines.get(0).contains("opened"));
        assertTrue(lines.get(1).contains("alert"));
        assertTrue(lines.get(2).contains("ended"));
    }

    static TrackedEvent event(UUID id, String coin, Level level, Phase phase, int updatedAfter) {
        return new TrackedEvent(EventSamples.pump(id, coin, level, phase, START, START.plusSeconds(updatedAfter)),
                new EventMemory("ABCUSDT", Map.of("ABCUSDT", 1.0), 1.2, 0, 1_000, 2_000,
                        EventMemory.NOT_INTERRUPTED, Map.of(), 1, 2, EventMemory.NOT_PAST_START, null, null, false,
                        null, null));
    }

    private static CoinLink link(String ticker) {
        return new CoinLink(ticker, "binance", "bybit", START, 1.5, 1.49);
    }

    private Event stored(UUID id) {
        return store.latest(50).stream().filter(event -> event.id().equals(id))
                .map(event -> EventJson.readEvent(event.json())).findFirst().orElseThrow();
    }

    private static long count(CapturedOutput output, String text) {
        return output.getAll().lines().filter(line -> line.contains(text)).count();
    }
}

package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.ChangeListener;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.itwillf.store.Publisher;
import com.itwillf.store.StoredEvent;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class EventFeedTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** So long that only a notification can be what made the feed look. */
    private static final Duration NEVER = Duration.ofMinutes(1);
    private static final Duration SHORT = Duration.ofMillis(200);

    private final Recorder heard = new Recorder();
    private String url;
    private HikariDataSource pool;
    private EventStore store;
    private Publisher publisher;
    private EventFeed feed;
    private int coins;

    @BeforeEach
    void open() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new EventStore(pool);
        publisher = store.claim();
    }

    @AfterEach
    void close() {
        if (feed != null) {
            feed.stop();
        }
        pool.close();
    }

    @Test
    void firstLoadAnnouncesNothing() {
        publish(3);
        publisher.heartbeat(status(10));

        start(NEVER, NEVER);

        assertThat(feed.revision()).isEqualTo(3);
        assertThat(feed.latest(50).events()).hasSize(3);
        assertThat(feed.latest(2).events()).hasSize(2);
        pause(Duration.ofMillis(500));
        assertThat(heard.events).isEmpty();
        assertThat(heard.statuses).isEmpty();
        assertThat(heard.restarts).isEmpty();
    }

    @Test
    void announcesEachChangeOnceInRevisionOrder() {
        start(NEVER, NEVER);
        var id = UUID.randomUUID();

        publisher.publish(List.of(event(id, "AAA", Phase.BUILDING), event()));
        publisher.publish(List.of(event(id, "AAA", Phase.FADING)));

        await().atMost(Duration.ofSeconds(3)).until(() -> feed.revision() == 3 && heard.has(3));
        pause(Duration.ofMillis(500));
        // The first publish may be seen before the second, or both at once, as the latest state.
        assertThat(heard.revisions()).isSorted().doesNotHaveDuplicates().contains(2L, 3L);
        assertThat(feed.latest(50).events()).hasSize(2);
    }

    @Test
    void announcesMoreThan500ChangesInOneGo() {
        start(NEVER, NEVER);

        publish(1201);

        await().atMost(Duration.ofSeconds(10)).until(() -> heard.events.size() >= 1201);
        assertThat(heard.revisions()).containsExactlyElementsOf(LongStream.rangeClosed(1, 1201).boxed().toList());
        assertThat(feed.revision()).isEqualTo(1201);
    }

    @Test
    void findsChangesWithoutANotification() {
        start(new EventFeed(store, () -> new ChangeListener(url)));

        sql("begin",
                "update publisher set revision = 1",
                "insert into event values (gen_random_uuid(), 1, 'SQL', 'move', 'building', now(), now(),"
                        + " true, '{\"coin\":\"SQL\"}')",
                "commit");

        await().atMost(Duration.ofSeconds(6)).until(() -> heard.has(1));
    }

    @Test
    void sendsStatusEveryTenSecondsEvenIfUnchanged() {
        publisher.heartbeat(status(10));
        long started = System.nanoTime();
        start(new EventFeed(store, () -> new ChangeListener(url)));

        await().atMost(Duration.ofSeconds(12)).until(() -> !heard.statuses.isEmpty());

        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isBetween(Duration.ofSeconds(10), Duration.ofSeconds(12));
        assertThat(pairCount(heard.statuses.getFirst())).isEqualTo(10);
    }

    @Test
    void announcesAChangedStatusAtOnceAndAnUnchangedOneAgainLater() {
        start(NEVER, Duration.ofSeconds(2));

        publisher.heartbeat(status(7));
        await().atMost(Duration.ofSeconds(1)).until(() -> heard.statuses.size() == 1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.statuses.size() == 2);

        assertThat(heard.statuses).extracting(EventFeedTest::pairCount).containsExactly(7, 7);
        assertThat(serverTime(heard.statuses.get(1))).isAfter(serverTime(heard.statuses.get(0)));
    }

    @Test
    void statusHasNoScannerBeforeTheFirstHeartbeat() {
        start(NEVER, NEVER);

        assertThat(JSON.readTree(feed.statusJson()).get("scanner").isNull()).isTrue();
        assertThat(serverTime(feed.statusJson())).isBetween(Instant.now().minusSeconds(5), Instant.now());
    }

    @Test
    void sinceReturnsChangesIncludingMerged() {
        start(NEVER, NEVER);
        var id = UUID.randomUUID();
        publisher.publish(List.of(event(id, "AAA", Phase.BUILDING), event()));
        publisher.publish(List.of(EventSamples.merged(id, "AAA", T0, T0.plusSeconds(5))));

        EventsReply reply = feed.since(1);

        assertThat(reply.reset()).isFalse();
        assertThat(reply.revision()).isEqualTo(3);
        assertThat(reply.events()).extracting(StoredEvent::revision).containsExactly(2L, 3L);
        assertThat(reply.events().get(1).id()).isEqualTo(id);
        assertThat(feed.since(3)).isEqualTo(new EventsReply(3, false, List.of()));
    }

    @Test
    void sinceResetsWhenMoreThan200Changed() {
        start(NEVER, NEVER);
        publish(201);

        EventsReply all = feed.since(0);
        assertThat(all.reset()).isTrue();
        assertThat(all.revision()).isEqualTo(201);
        assertThat(all.events()).hasSize(50);

        EventsReply allButOne = feed.since(1);
        assertThat(allButOne.reset()).isFalse();
        assertThat(allButOne.events()).hasSize(200);
    }

    @Test
    void sinceResetsWhenTheCallerIsAheadOfTheDatabase() {
        start(NEVER, NEVER);
        publish(2);

        EventsReply reply = feed.since(3);

        assertThat(reply.reset()).isTrue();
        assertThat(reply.revision()).isEqualTo(2);
        assertThat(reply.events()).hasSize(2);
    }

    @Test
    void databaseDownServesMemory(CapturedOutput output) {
        publish(3);
        publisher.heartbeat(status(10));
        start(SHORT, Duration.ofMillis(500));

        TestDatabase.cutOff(url);
        try {
            assertThat(feed.latest(50).events()).hasSize(3);
            assertThat(feed.since(feed.revision())).isEqualTo(new EventsReply(3, false, List.of()));
            assertThat(feed.since(4)).isEqualTo(new EventsReply(4, false, List.of()));
            EventsReply behind = feed.since(feed.revision() - 1);
            assertThat(behind.reset()).isTrue();
            assertThat(behind.revision()).isEqualTo(3);
            assertThat(behind.events()).hasSize(3);

            // Status keeps coming, with the last known scanner record and the current time.
            heard.statuses.clear();
            Instant since = Instant.now();
            await().atMost(Duration.ofSeconds(8)).until(() -> heard.statuses.size() >= 3);
            assertThat(heard.statuses).extracting(EventFeedTest::pairCount).containsOnly(10);
            assertThat(serverTime(heard.statuses.getLast())).isAfter(since);
        } finally {
            TestDatabase.restore(url);
        }

        // The scanner is another process with a pool of its own. This one, the web app's, may
        // take some seconds to connect again.
        try (var scanners = Database.open(url, 1)) {
            new EventStore(scanners).claim().publish(List.of(event()));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> heard.has(4));
        assertThat(output.getAll()).containsOnlyOnce("Cannot follow the database");
        assertThat(output.getAll()).containsOnlyOnce("Following the database again");
    }

    @Test
    void doesNotLogWhereTheDatabaseIs(CapturedOutput output) {
        String nobody = "postgresql://u:p@localhost:1/db";
        try (var unreachable = Database.open(nobody, 1)) {
            // First only listening fails, then reading too.
            feed = new EventFeed(store, () -> new ChangeListener(nobody), SHORT, NEVER);
            start(feed);
            await().atMost(Duration.ofSeconds(5)).until(() -> output.getAll().contains("Cannot listen for changes"));
            feed.stop();
            feed = new EventFeed(new EventStore(unreachable), () -> new ChangeListener(nobody), SHORT, NEVER);
            feed.start();
            await().atMost(Duration.ofSeconds(10))
                    .until(() -> output.getAll().contains("Cannot follow the database"));
        }

        assertThat(output.getAll()).doesNotContain("localhost:1 ");
    }

    @Test
    void sinceAnswersAtOnceWhileTheDatabaseCannotBeRead(CapturedOutput output) {
        publish(3);
        start(SHORT, NEVER);

        TestDatabase.cutOff(url);
        try {
            await().atMost(Duration.ofSeconds(10))
                    .until(() -> output.getAll().contains("Cannot follow the database"));

            long started = System.nanoTime();
            EventsReply behind = feed.since(2);

            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(200));
            assertThat(behind.reset()).isTrue();
            assertThat(behind.events()).hasSize(3);
        } finally {
            TestDatabase.restore(url);
        }

        await().atMost(Duration.ofSeconds(10))
                .until(() -> output.getAll().contains("Following the database again"));
        // Read from the database: memory could answer a caller that is behind only with a reset.
        EventsReply changes = feed.since(2);
        assertThat(changes.reset()).isFalse();
        assertThat(changes.events()).extracting(StoredEvent::revision).containsExactly(3L);
    }

    @Test
    void survivesAStoreFailure() {
        start(SHORT, NEVER);
        sql("alter table scanner_status rename to hidden");
        pause(Duration.ofSeconds(2));

        sql("alter table hidden rename to scanner_status");
        publish(1);

        await().atMost(Duration.ofSeconds(5)).until(() -> heard.has(1));
    }

    @Test
    void aListenerThatThrowsStopsNeitherTheFeedNorTheOthers() {
        feed = new EventFeed(store, () -> new ChangeListener(url), NEVER, NEVER);
        feed.addListener(new EventFeed.Listener() {
            @Override
            public void event(StoredEvent event) {
                throw new IllegalStateException("broken listener");
            }

            @Override
            public void status(String statusJson) {
                throw new IllegalStateException("broken listener");
            }

            @Override
            public void restarted() {
                throw new IllegalStateException("broken listener");
            }
        });
        start(feed);

        publish(2);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(3));

        assertThat(heard.revisions()).containsExactly(1L, 2L, 3L);
    }

    @Test
    void anErrorFromAListenerStopsNeitherTheFeedNorTheOthers(CapturedOutput output) {
        feed = feed(NEVER, NEVER);
        feed.addListener(new EventFeed.Listener() {
            @Override
            public void event(StoredEvent event) {
                throw new AssertionError("broken listener");
            }

            @Override
            public void status(String statusJson) {
                throw new AssertionError("broken listener");
            }

            @Override
            public void restarted() {
                throw new AssertionError("broken listener");
            }
        });
        start(feed);

        publish(2);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(3));

        assertThat(heard.revisions()).containsExactly(1L, 2L, 3L);
        assertThat(output.getAll()).contains("An event feed listener failed");
    }

    @Test
    void survivesAnErrorWhileReading(CapturedOutput output) {
        var failure = new AtomicReference<Throwable>();
        store = new EventStore(failing(failure));
        start(SHORT, NEVER);
        failure.set(new AssertionError("broken read"));
        await().atMost(Duration.ofSeconds(3))
                .until(() -> output.getAll().contains("Cannot follow the database"));
        assertThat(output.getAll()).contains("at com.itwillf.web.live.EventFeedTest.survivesAnErrorWhileReading(");

        failure.set(null);
        publish(1);

        await().atMost(Duration.ofSeconds(5)).until(() -> heard.has(1));
    }

    @Test
    void keepsReadingWhileListeningFails(CapturedOutput output) {
        feed = new EventFeed(store, () -> new ChangeListener("postgresql://u:p@localhost:1/db"), NEVER, NEVER);
        start(feed);

        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(1));
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));

        assertThat(output.getAll()).containsOnlyOnce("Cannot listen for changes");
        assertThat(output.getAll()).doesNotContain("Cannot follow the database");
    }

    @Test
    void sinceDoesNotHideAFailureThatIsNotTheStores() {
        var failure = new AtomicReference<Throwable>();
        store = new EventStore(failing(failure));
        start(NEVER, NEVER);

        failure.set(new IllegalStateException("a bug"));

        assertThatThrownBy(() -> feed.since(0)).isSameAs(failure.get());
    }

    @Test
    void readersCannotChangeTheLatestList() {
        publish(2);
        start(NEVER, NEVER);

        assertThatThrownBy(() -> feed.latest(50).events().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(3));
        assertThatThrownBy(() -> feed.latest(50).events().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void databaseRestoredFromBackupRestartsTheFeed() {
        publish(1);
        var kept = feed(SHORT, NEVER);
        var seenAtRestart = new CopyOnWriteArrayList<Long>();
        kept.addListener(new Recorder() {
            @Override
            public void restarted() {
                seenAtRestart.add(kept.revision());
            }
        });
        start(kept);
        List<StoredEvent> old = feed.latest(50).events();
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));

        sql("begin", "delete from event where revision > 1", "update publisher set revision = 1", "commit");

        await().atMost(Duration.ofSeconds(3)).until(() -> !heard.restarts.isEmpty());
        assertThat(feed.revision()).isEqualTo(1);
        assertThat(feed.latest(50).events()).isEqualTo(old);
        assertThat(seenAtRestart).containsExactly(1L);

        heard.events.clear();
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));
        assertThat(heard.restarts).hasSize(1);
    }

    @Test
    void canBeStoppedAndStartedAgain() {
        start(NEVER, NEVER);
        feed.stop();
        assertThat(feed.isRunning()).isFalse();
        publish(1);

        feed.start();

        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(1));
    }

    /** The pool, except that while {@code failure} holds something, asking for a connection throws it. */
    private DataSource failing(AtomicReference<Throwable> failure) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Throwable thrown = failure.get();
                    if (thrown != null) {
                        throw thrown;
                    }
                    return pool.getConnection();
                });
    }

    private EventFeed feed(Duration poll, Duration statusInterval) {
        return new EventFeed(store, () -> new ChangeListener(url), poll, statusInterval);
    }

    private void start(Duration poll, Duration statusInterval) {
        start(feed(poll, statusInterval));
    }

    private void start(EventFeed started) {
        feed = started;
        feed.addListener(heard);
        feed.start();
        await().atMost(Duration.ofSeconds(5)).until(feed::loaded);
    }

    private Event event() {
        return event(UUID.randomUUID(), "C" + coins++, Phase.BUILDING);
    }

    private static Event event(UUID id, String coin, Phase phase) {
        return EventSamples.pump(id, coin, Level.MOVE, phase, T0, T0.plusSeconds(1));
    }

    private void publish(int count) {
        publisher.publish(IntStream.range(0, count).mapToObj(i -> event()).toList());
    }

    private static ScannerStatus status(int pairs) {
        return new ScannerStatus(T0, pairs, List.of(new ExchangeStatus("binance", true)));
    }

    private static int pairCount(String statusJson) {
        return JSON.readTree(statusJson).get("scanner").get("pairCount").asInt();
    }

    private static Instant serverTime(String statusJson) {
        return Instant.parse(JSON.readTree(statusJson).get("serverTime").asString());
    }

    private void sql(String... statements) {
        try (var connection = Database.connect(url);
             var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static class Recorder implements EventFeed.Listener {
        final List<StoredEvent> events = new CopyOnWriteArrayList<>();
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final List<Boolean> restarts = new CopyOnWriteArrayList<>();

        @Override
        public void event(StoredEvent event) {
            events.add(event);
        }

        @Override
        public void status(String statusJson) {
            statuses.add(statusJson);
        }

        @Override
        public void restarted() {
            restarts.add(true);
        }

        List<Long> revisions() {
            return new ArrayList<>(events).stream().map(StoredEvent::revision).toList();
        }

        boolean has(long revision) {
            return revisions().contains(revision);
        }
    }
}

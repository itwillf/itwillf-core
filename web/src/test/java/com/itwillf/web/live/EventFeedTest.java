package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.PageEvent;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.web.testing.FakeScanner;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(OutputCaptureExtension.class)
class EventFeedTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration NEVER = Duration.ofMinutes(1);

    private final Recorder heard = new Recorder();
    private final FakeScanner scanner = new FakeScanner();
    private EventFeed feed;
    private int coins;

    @AfterEach
    void close() {
        if (feed != null) {
            feed.stop();
        }
        scanner.close();
    }

    @Test
    void firstLoadAnnouncesNothing() {
        publish(3);
        scanner.heartbeat(status(10));

        start(NEVER);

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
        start(NEVER);
        var id = UUID.randomUUID();

        scanner.publish(List.of(event(id, "AAA", Phase.BUILDING), event()));
        scanner.publish(event(id, "AAA", Phase.FADING));

        await().atMost(Duration.ofSeconds(3)).until(() -> feed.revision() == 3 && heard.has(3));
        pause(Duration.ofMillis(500));
        // The first publish may be seen before the second, or both at once, as the latest state.
        assertThat(heard.revisions()).isSorted().doesNotHaveDuplicates().contains(2L, 3L);
        assertThat(feed.latest(50).events()).hasSize(2);
    }

    @Test
    void announcesManyChangesInOneGo() {
        start(NEVER);

        publish(500);

        await().atMost(Duration.ofSeconds(10)).until(() -> heard.events.size() >= 500);
        assertThat(heard.revisions()).containsExactlyElementsOf(LongStream.rangeClosed(1, 500).boxed().toList());
        assertThat(feed.latest(50).events()).hasSize(50);
    }

    @Test
    void sendsStatusEveryTenSecondsEvenIfUnchanged() {
        scanner.heartbeat(status(10));
        long started = System.nanoTime();
        feed = new EventFeed(new ScannerLink(scanner.url()));
        start(feed);

        await().atMost(Duration.ofSeconds(13)).until(() -> !heard.statuses.isEmpty());

        assertThat(Duration.ofNanos(System.nanoTime() - started))
                .isBetween(Duration.ofSeconds(10), Duration.ofSeconds(13));
        assertThat(pairCount(heard.statuses.getFirst())).isEqualTo(10);
    }

    @Test
    void announcesAChangedStatusAtOnceAndAnUnchangedOneAgainLater() {
        start(Duration.ofSeconds(2));

        scanner.heartbeat(status(7));
        await().atMost(Duration.ofSeconds(1)).until(() -> heard.statuses.size() == 1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.statuses.size() == 2);

        assertThat(heard.statuses).extracting(EventFeedTest::pairCount).containsExactly(7, 7);
        assertThat(serverTime(heard.statuses.get(1))).isAfter(serverTime(heard.statuses.get(0)));
    }

    @Test
    void statusHasNoScannerBeforeTheFirstHeartbeat() {
        start(NEVER);

        assertThat(JSON.readTree(feed.statusJson()).get("scanner").isNull()).isTrue();
        assertThat(serverTime(feed.statusJson())).isBetween(Instant.now().minusSeconds(5), Instant.now());
    }

    @Test
    void sinceReturnsChangesIncludingMerged() {
        start(NEVER);
        var id = UUID.randomUUID();
        scanner.publish(List.of(event(id, "AAA", Phase.BUILDING), event()));
        scanner.publish(EventSamples.merged(id, "AAA", T0, T0.plusSeconds(5)));
        await().atMost(Duration.ofSeconds(3)).until(() -> feed.revision() == 3);

        Changes reply = feed.since(1);

        assertThat(reply.reset()).isFalse();
        assertThat(reply.revision()).isEqualTo(3);
        assertThat(reply.events()).extracting(PageEvent::revision).containsExactly(2L, 3L);
        assertThat(reply.events().get(1).id()).isEqualTo(id);
        assertThat(feed.latest(50).events()).hasSize(1);
        assertThat(feed.since(3)).isEqualTo(new Changes(3, false, List.of()));
    }

    @Test
    void sinceResetsWhenMoreThan200Changed() {
        start(NEVER);
        publish(201);
        await().atMost(Duration.ofSeconds(3)).until(() -> feed.revision() == 201);

        Changes all = feed.since(0);
        assertThat(all.reset()).isTrue();
        assertThat(all.revision()).isEqualTo(201);
        assertThat(all.events()).hasSize(50);

        Changes allButOne = feed.since(1);
        assertThat(allButOne.reset()).isFalse();
        assertThat(allButOne.events()).hasSize(200);
    }

    @Test
    void aMachineThatHasJustStartedKnowsWhatChangedBeforeIt() {
        publish(5);
        start(NEVER);

        Changes reply = feed.since(3);

        assertThat(reply.reset()).isFalse();
        assertThat(reply.events()).extracting(PageEvent::revision).containsExactly(4L, 5L);
    }

    @Test
    void sinceResetsWhenTheCallerIsAheadOfTheScanner() {
        publish(2);
        start(NEVER);

        Changes reply = feed.since(3);

        assertThat(reply.reset()).isTrue();
        assertThat(reply.revision()).isEqualTo(2);
        assertThat(reply.events()).hasSize(2);
    }

    /** As in every deploy of the scanner. */
    @Test
    void servesFromMemoryWhileTheScannerIsAwayAndGetsOnlyWhatItMissed(CapturedOutput output) {
        publish(3);
        scanner.heartbeat(status(10));
        start(Duration.ofMillis(500));

        scanner.stop();
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getAll().contains("Cannot follow the scanner"));
        assertThat(feed.latest(50).events()).hasSize(3);
        assertThat(feed.since(3)).isEqualTo(new Changes(3, false, List.of()));
        assertThat(feed.since(4)).isEqualTo(new Changes(4, false, List.of()));
        assertThat(feed.since(2).events()).extracting(PageEvent::revision).containsExactly(3L);
        // Status keeps coming, with the last known scanner record and the current time.
        heard.statuses.clear();
        Instant since = Instant.now();
        await().atMost(Duration.ofSeconds(8)).until(() -> heard.statuses.size() >= 3);
        assertThat(heard.statuses).extracting(EventFeedTest::pairCount).containsOnly(10);
        assertThat(serverTime(heard.statuses.getLast())).isAfter(since);

        publish(1);
        scanner.start();

        await().atMost(Duration.ofSeconds(10)).until(() -> heard.has(4));
        assertThat(heard.revisions()).containsExactly(4L);
        assertThat(heard.restarts).isEmpty();
        assertThat(scanner.asked).containsExactly(null, "since=3");
        await().until(() -> output.getAll().contains("Following the scanner again"));
        assertThat(output.getAll()).containsOnlyOnce("Cannot follow the scanner");
    }

    @Test
    void startsWithoutAScannerAndLoadsWhenItComes() {
        scanner.stop();
        feed = feed(NEVER, NEVER);
        feed.addListener(heard);
        feed.start();
        pause(Duration.ofSeconds(1));
        assertThat(feed.loaded()).isFalse();

        publish(1);
        scanner.start();

        await().atMost(Duration.ofSeconds(5)).until(feed::loaded);
        assertThat(feed.latest(50).events()).hasSize(1);
    }

    @Test
    void connectsAgainIfTheScannerFallsSilent(CapturedOutput output) {
        scanner.patienceMs = 60_000;
        feed = feed(NEVER, Duration.ofMillis(500));
        start(feed);

        await().atMost(Duration.ofSeconds(6)).until(() -> scanner.asked.size() >= 2);

        assertThat(output.getAll()).contains("The scanner has been silent");
    }

    @Test
    void survivesALineItCannotRead(CapturedOutput output) throws IOException {
        var requests = new AtomicInteger();
        var odd = HttpServer.create(new InetSocketAddress(0), 0);
        odd.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        odd.createContext("/feed", exchange -> {
            String body = switch (requests.incrementAndGet()) {
                case 1 -> "not json\n";
                case 2 -> "{\"revision\":1}\n";
                // With what a newer scanner may add.
                default -> "{\"revision\":1,\"reset\":true,\"completeAfter\":0,\"new\":1,\"scanner\":null,\"events\":["
                        + "{\"id\":\"" + new UUID(0, 1) + "\",\"revision\":1,\"startedAt\":\"" + T0
                        + "\",\"onPage\":true,\"new\":2,\"body\":{\"coin\":\"币\",\"new\":[3.5]}}]}\n";
            };
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        odd.start();
        try {
            feed = new EventFeed(new ScannerLink("http://localhost:" + odd.getAddress().getPort()));
            start(feed);
            assertThat(feed.latest(1).events().getFirst().json()).isEqualTo("{\"coin\":\"币\",\"new\":[3.5]}");
            assertThat(output.getAll()).contains("Cannot follow the scanner");
        } finally {
            odd.stop(0);
        }
    }

    @Test
    void aListenerThatFailsStopsNeitherTheFeedNorTheOthers(CapturedOutput output) {
        feed = feed(NEVER, NEVER);
        feed.addListener(failing(() -> {
            throw new IllegalStateException("broken listener");
        }));
        feed.addListener(failing(() -> {
            throw new AssertionError("broken listener");
        }));
        start(feed);

        publish(2);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(3));

        assertThat(heard.revisions()).containsExactly(1L, 2L, 3L);
        assertThat(output.getAll()).contains("An event feed listener failed");
    }

    @Test
    void restartsThePagesIfTheRevisionGoesBack() {
        publish(1);
        feed = feed(NEVER, NEVER);
        var seenAtRestart = new CopyOnWriteArrayList<Long>();
        feed.addListener(new Recorder() {
            @Override
            public void restarted() {
                seenAtRestart.add(feed.revision());
            }
        });
        start(feed);
        List<PageEvent> old = feed.latest(50).events();
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));

        scanner.goBackTo(1);

        await().atMost(Duration.ofSeconds(3)).until(() -> !heard.restarts.isEmpty());
        assertThat(feed.latest(50).events()).isEqualTo(old);
        assertThat(seenAtRestart).containsExactly(1L);
        heard.events.clear();
        publish(1);
        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(2));
        assertThat(heard.restarts).hasSize(1);
    }

    @Test
    void restartsThePagesIfItMayHaveMissedSomething() {
        publish(1);
        start(NEVER);
        scanner.stop();
        publish(3);
        scanner.forgetChanges();

        scanner.start();

        await().atMost(Duration.ofSeconds(5)).until(() -> !heard.restarts.isEmpty());
        assertThat(feed.revision()).isEqualTo(4);
        assertThat(heard.events).isEmpty();
        assertThat(feed.since(1).reset()).isTrue();
    }

    @Test
    void canBeStoppedAndStartedAgain() {
        start(NEVER);
        long startedAt = System.nanoTime();
        feed.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(1));
        assertThat(feed.isRunning()).isFalse();
        publish(1);

        feed.start();

        await().atMost(Duration.ofSeconds(3)).until(() -> heard.has(1));
    }

    @Test
    void refusesAnAddressThatIsNone() {
        assertThatThrownBy(() -> new ScannerLink("itwillf-scanner.internal:8081"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScannerLink("")).isInstanceOf(IllegalArgumentException.class);
    }

    private static EventFeed.Listener failing(Runnable failure) {
        return new EventFeed.Listener() {
            @Override
            public void event(PageEvent event) {
                failure.run();
            }

            @Override
            public void status(String statusJson) {
                failure.run();
            }

            @Override
            public void restarted() {
                failure.run();
            }
        };
    }

    private EventFeed feed(Duration statusInterval, Duration maxSilence) {
        return new EventFeed(new ScannerLink(scanner.url()), statusInterval, maxSilence);
    }

    private void start(Duration statusInterval) {
        start(feed(statusInterval, NEVER));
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
        scanner.publish(IntStream.range(0, count).mapToObj(i -> event()).toList());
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

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static class Recorder implements EventFeed.Listener {
        final List<PageEvent> events = new CopyOnWriteArrayList<>();
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final List<Boolean> restarts = new CopyOnWriteArrayList<>();

        @Override
        public void event(PageEvent event) {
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
            return new ArrayList<>(events).stream().map(PageEvent::revision).toList();
        }

        boolean has(long revision) {
            return revisions().contains(revision);
        }
    }
}

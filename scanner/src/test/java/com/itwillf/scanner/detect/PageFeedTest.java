package com.itwillf.scanner.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The feed and its servlet in a real web server, with a real database. */
class PageFeedTest {

    private static final Instant START = Instant.parse("2026-12-29T10:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 1);
    private final EventStore store = new EventStore(pool);
    private final PageFeed feed = new PageFeed(store);
    private final List<AutoCloseable> open = new ArrayList<>();
    private final Tomcat tomcat = new Tomcat();

    @BeforeEach
    void serve() throws Exception {
        tomcat.setBaseDir(System.getProperty("java.io.tmpdir"));
        tomcat.setPort(0);
        tomcat.getConnector();
        var context = tomcat.addContext("", null);
        Tomcat.addServlet(context, "feed", new PageFeedServlet(feed, Duration.ofMillis(500)));
        context.addServletMappingDecoded("/feed", "feed");
        tomcat.start();
    }

    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable one : open) {
            one.close();
        }
        feed.close();
        tomcat.stop();
        tomcat.destroy();
        pool.close();
    }

    @Test
    void sendsEverythingAndThenEachChange() throws Exception {
        var publisher = store.claim();
        publisher.publish(List.of(event(1), event(2)));
        feed.read();
        BufferedReader lines = follow("");

        JsonNode first = next(lines);
        assertTrue(first.get("reset").asBoolean());
        assertEquals(2, first.get("revision").asLong());
        assertEquals(0, first.get("completeAfter").asLong());
        assertTrue(first.get("scanner").isNull());
        assertEquals(2, first.get("events").size());
        JsonNode sent = first.get("events").get(0);
        assertEquals("币1", sent.get("body").get("coin").asString());
        assertEquals(START.plusSeconds(1).toString(), sent.get("startedAt").asString());
        assertTrue(sent.get("onPage").asBoolean());

        publisher.publish(List.of(EventSamples.merged(id(1), "币1", START.plusSeconds(1), START.plusSeconds(9))));
        feed.read();
        JsonNode change = nextWithEvents(lines);
        assertFalse(change.get("reset").asBoolean());
        assertEquals(1, change.get("events").size());
        assertFalse(change.get("events").get(0).get("onPage").asBoolean());

        publisher.heartbeat(new ScannerStatus(START, 7, List.of()));
        feed.read();
        JsonNode status;
        do {
            status = next(lines);
        } while (status.get("scanner").isNull());
        assertEquals(7, status.get("scanner").get("pairCount").asInt());
        assertEquals(3, status.get("revision").asLong());
    }

    @Test
    void saysSomethingNowAndThenEvenIfNothingChanges() throws Exception {
        feed.read();
        BufferedReader lines = follow("");
        next(lines);

        long startedAt = System.nanoTime();
        assertEquals(0, next(lines).get("events").size());
        long tookMs = (System.nanoTime() - startedAt) / 1_000_000;
        assertTrue(tookMs > 300 && tookMs < 2_000, tookMs + " ms");
    }

    @Test
    void whoComesBackGetsOnlyWhatItMissedAlsoFromANewScanner() throws Exception {
        store.claim().publish(IntStream.rangeClosed(1, 300).mapToObj(PageFeedTest::event).toList());
        feed.read();

        assertEquals(List.of(299L, 300L), revisions(next(follow("?since=298"))));
        JsonNode longAway = next(follow("?since=99"));
        assertTrue(longAway.get("reset").asBoolean());
        assertEquals(100, longAway.get("completeAfter").asLong());
        assertEquals(200, longAway.get("events").size());
    }

    @Test
    void waitsForWhatTheOtherScannerHasAlreadySent() throws Exception {
        var publisher = store.claim();
        publisher.publish(List.of(event(1)));
        feed.read();
        publisher.publish(List.of(event(2)));
        BufferedReader lines = follow("?since=2");
        Thread.sleep(500);

        feed.read();

        JsonNode line = next(lines);
        assertFalse(line.get("reset").asBoolean());
        assertEquals(2, line.get("revision").asLong());
    }

    @Test
    void startsAgainIfTheDatabaseWentBack() throws Exception {
        store.claim().publish(List.of(event(1), event(2)));
        feed.read();
        BufferedReader lines = follow("?since=2");
        next(lines);

        try (var connection = Database.connect(url); var statement = connection.createStatement()) {
            statement.execute("begin; delete from event where revision > 1; update publisher set revision = 1; commit");
        }
        feed.read();

        JsonNode line;
        do {
            line = next(lines);
        } while (!line.get("reset").asBoolean());
        assertEquals(List.of(1L), revisions(line));
        assertEquals(1, line.get("revision").asLong());
    }

    @Test
    void readsMoreThanOneBatch() throws SQLException {
        var publisher = store.claim();
        feed.read();
        publisher.publish(IntStream.rangeClosed(1, 1201).mapToObj(PageFeedTest::event).toList());

        feed.read();

        assertDoesFollow(1201);
    }

    private void assertDoesFollow(long revision) {
        try {
            assertEquals(revision, next(follow("")).get("revision").asLong());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void refusesUntilItHasReadTheDatabaseAndWhenItCloses() throws Exception {
        assertEquals(503, connect("").getResponseCode());
        feed.read();
        assertEquals(400, connect("?since=x").getResponseCode());
        BufferedReader lines = follow("");
        next(lines);

        feed.close();

        String line;
        do {
            line = lines.readLine();
        } while (line != null);
        assertNull(line);
        assertEquals(503, connect("").getResponseCode());
    }

    @Test
    void thePublisherKeepsItUpToDateBeforeAndAfterItTakesOver() throws Exception {
        var before = store.claim();
        before.publish(List.of(event(1)));
        try (var publisher = new EventPublisher(new Takeover(store, Set.of("binance"), Clock.systemUTC()), feed)) {
            publisher.start(Optional::empty);
            FakeBinance.await("the first read", feed::isReady);
            BufferedReader lines = follow("");
            next(lines);

            before.publish(List.of(event(2)));
            assertEquals(List.of(2L), revisions(nextWithEvents(lines)));

            publisher.begin();
            publisher.changed(EventPublisherTest.event(id(3), "C3", Level.MOVE, Phase.BUILDING, 0));
            JsonNode line;
            do {
                line = nextWithEvents(lines);
            } while (!line.toString().contains("\"C3\""));
        }
    }

    private HttpURLConnection connect(String query) throws IOException {
        var connection = (HttpURLConnection) URI.create("http://localhost:" + tomcat.getConnector().getLocalPort()
                + "/feed" + query).toURL().openConnection();
        connection.setReadTimeout(5_000);
        return connection;
    }

    private BufferedReader follow(String query) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(connect(query).getInputStream(), StandardCharsets.UTF_8));
        open.add(feed::close); // or closing the reader would wait for more
        open.add(reader);
        return reader;
    }

    private static JsonNode next(BufferedReader lines) throws IOException {
        String line = lines.readLine();
        assertNotNull(line, "a line");
        return JSON.readTree(line);
    }

    private static JsonNode nextWithEvents(BufferedReader lines) throws IOException {
        JsonNode line;
        do {
            line = next(lines);
        } while (line.get("events").isEmpty());
        return line;
    }

    private static List<Long> revisions(JsonNode line) {
        var revisions = new ArrayList<Long>();
        line.get("events").forEach(event -> revisions.add(event.get("revision").asLong()));
        return revisions;
    }

    private static UUID id(int number) {
        return new UUID(0, number);
    }

    private static Event event(int number) {
        Instant at = START.plusSeconds(number);
        return EventSamples.pump(id(number), "币" + number, Level.MOVE, Phase.BUILDING, at, at);
    }
}

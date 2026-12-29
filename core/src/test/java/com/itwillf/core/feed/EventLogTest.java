package com.itwillf.core.feed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class EventLogTest {

    private static final Instant START = Instant.parse("2026-12-29T10:00:00Z");

    private final EventLog log = new EventLog();

    @Test
    void knowsNothingBeforeTheFirstLoad() {
        assertFalse(log.isLoaded());
        assertThrows(IllegalStateException.class, () -> log.add(1, List.of()));
    }

    @Test
    void givesTheNewestStartFirstWithoutWhatWasMerged() {
        log.load(3, 0, List.of(event(1, 1, 10, true), event(2, 2, 30, true), event(3, 3, 20, false)));

        assertEquals(List.of(2L, 1L), revisions(log.latest(50)));
        assertEquals(List.of(2L), revisions(log.latest(1)));
    }

    @Test
    void givesOnlyWhatChangedAndTheMergedToo() {
        log.load(2, 0, List.of(event(1, 1, 1, true), event(2, 2, 2, true)));
        log.add(4, List.of(event(1, 3, 1, false), event(3, 4, 3, true)));

        assertEquals(new Changes(4, false, List.of(event(1, 3, 1, false), event(3, 4, 3, true))), log.since(2, 200));
        assertEquals(new Changes(4, false, List.of()), log.since(4, 200));
        assertEquals(3, log.all().events().size());
        assertTrue(log.all().reset());
    }

    @Test
    void doesNotGuessWhatItMayHaveMissed() {
        log.load(10, 7, List.of(event(1, 8, 1, true), event(2, 10, 2, true)));

        assertNull(log.since(6, 200), "before what it knows");
        assertNull(log.since(11, 200), "yet to come");
        assertNull(log.since(7, 1), "too many");
        assertEquals(List.of(8L, 10L), revisions(log.since(7, 2).events()));
    }

    @Test
    void forgetsOldChangesButNotTheNewestEvents() {
        // The newest events change first, and older ones ever after.
        log.load(0, 0, List.of());
        log.add(100, LongStream.rangeClosed(1, 100).mapToObj(i -> event(i, i, 100_000 + i, true)).toList());
        for (long i = 101; i <= 5_000; i++) {
            log.add(i, List.of(event(i, i, i, true)));
        }

        assertEquals(100, log.latest(200).stream().filter(event -> event.revision() <= 100).count());
        assertTrue(log.all().events().size() <= 700, "it stays small");
        assertNull(log.since(1_000, 10_000));
        assertEquals(500, log.since(4_500, 500).events().size());
        assertTrue(log.completeAfter() <= 4_500);
    }

    @Test
    void aLineIsOneLineAndCarriesTheBodyAsItIs() {
        var event = new PageEvent(new UUID(0, 1), 5, START, true, "{\"new\": \"field\"}");

        assertEquals("""
                {"revision":5,"reset":true,"completeAfter":3,"scanner":{"pairCount": 7},"events":[\
                {"id":"00000000-0000-0000-0000-000000000001","revision":5,"startedAt":"2026-12-29T10:00:00Z",\
                "onPage":true,"body":{"new": "field"}}]}
                """, FeedLine.write(new Changes(5, true, List.of(event)), 3, "{\"pairCount\": 7}"));
        assertEquals("{\"revision\":0,\"reset\":false,\"completeAfter\":0,\"scanner\":null,\"events\":[]}\n",
                FeedLine.write(new Changes(0, false, List.of()), 0, null));
    }

    private static PageEvent event(long id, long revision, long startedAfter, boolean onPage) {
        return new PageEvent(new UUID(0, id), revision, START.plusSeconds(startedAfter), onPage, "{}");
    }

    private static List<Long> revisions(List<PageEvent> events) {
        return events.stream().map(PageEvent::revision).toList();
    }
}

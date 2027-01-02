package com.itwillf.store;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.Extreme;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.feed.PageEvent;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.MessageFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventStoreTest {

    private static final Instant START = Instant.parse("2026-12-25T10:00:00Z");
    private static final UUID A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID B = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    private String url;
    private HikariDataSource pool;
    private EventStore store;

    @BeforeEach
    void openStore() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new EventStore(pool);
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    @Test
    void eachClaimTakesTheNextPublisherNumber() {
        assertEquals(1, store.claim().number());
        assertEquals(2, store.claim().number());
    }

    @Test
    void aFailingRollbackDoesNotHideTheFailureThatCausedIt() {
        var rollbackFailure = new SQLException("the connection is gone");
        Connection broken = fake(Connection.class, method -> {
            if (method.equals("rollback")) {
                throw rollbackFailure;
            }
            return null;
        });
        DataSource dataSource = fake(DataSource.class, method -> broken);
        var sqlFailure = new SQLException("the statement failed");
        var bug = new IllegalStateException("a bug");

        var wrapped = assertThrows(StoreException.class, () -> EventStore.inTransaction(dataSource, connection -> {
            throw sqlFailure;
        }));
        var unwrapped = assertThrows(IllegalStateException.class,
                () -> EventStore.inTransaction(dataSource, connection -> {
                    throw bug;
                }));

        assertSame(sqlFailure, wrapped.getCause());
        assertSame(bug, unwrapped);
        assertArrayEquals(new Throwable[] {rollbackFailure}, sqlFailure.getSuppressed());
        assertArrayEquals(new Throwable[] {rollbackFailure}, bug.getSuppressed());
    }

    private interface Calls {
        Object call(String method) throws SQLException;
    }

    private static <T> T fake(Class<T> type, Calls calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> calls.call(method.getName())));
    }

    @Test
    void revisionsIncreaseAcrossEvents() {
        var publisher = store.claim();

        var first = publisher.publish(List.of(building(A, 0), building(B, 0)));
        var second = publisher.publish(List.of(building(A, 10)));

        assertEquals(List.of(1L, 2L), first.stream().map(Event::revision).toList());
        assertEquals(List.of(3L), second.stream().map(Event::revision).toList());
        assertEquals(3, store.currentRevision());
    }

    @Test
    void bodyCarriesItsOwnRevision() {
        store.claim().publish(List.of(building(A, 0)));

        PageEvent stored = store.latest(1).get(0);

        assertEquals(A, stored.id());
        assertEquals(1, stored.revision());
        assertEquals(building(A, 0).withRevision(1), EventJson.readEvent(stored.json()));
    }

    @Test
    void anUpdateReplacesTheEvent() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        Event update = sample(A, Level.ALERT, Phase.PEAKING, 0, 10);

        publisher.publish(List.of(update));

        var latest = store.latest(50);
        assertEquals(1, latest.size());
        assertEquals(update.withRevision(2), EventJson.readEvent(latest.get(0).json()));
    }

    @Test
    void anEventFromBeforeItHadPricesCanBeRead() throws SQLException {
        store.claim().publish(List.of(building(A, 0)));
        execute("update event set body = body - 'startPrice' - 'price'");

        Event event = EventJson.readEvent(store.latest(1).getFirst().json());

        assertNull(event.startPrice());
        assertNull(event.price());
    }

    @Test
    void latestIsNewestStartFirst() {
        var publisher = store.claim();
        publisher.publish(List.of(
                sample(A, Level.MOVE, Phase.BUILDING, 0, 0),
                sample(B, Level.MOVE, Phase.BUILDING, 30, 30)));

        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 60)));

        assertEquals(List.of(B, A), ids(store.latest(50)));
        assertEquals(List.of(B), ids(store.latest(1)));
    }

    @Test
    void mergedLeavesLatestButIsReportedAsChanged() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0), building(B, 0)));

        publisher.publish(List.of(EventSamples.merged(A, "ABC", START, START.plusSeconds(10))));

        assertEquals(List.of(B), ids(store.latest(50)));
        assertEquals(List.of(A), ids(store.changedAfter(2, 50)));
    }

    @Test
    void anEventThatEndedForAnotherReasonStaysInLatest() {
        store.claim().publish(List.of(sample(A, Level.MOVE, Phase.OVER, 0, 10)));

        assertEquals(List.of(A), ids(store.latest(50)));
    }

    @Test
    void changedAfterReturnsOnlyTheLatestState() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        publisher.publish(List.of(building(B, 0)));
        publisher.publish(List.of(building(A, 10)));
        publisher.publish(List.of(building(A, 20)));

        var changed = store.changedAfter(0, 50);

        assertEquals(List.of(B, A), ids(changed));
        assertEquals(List.of(2L, 4L), changed.stream().map(PageEvent::revision).toList());
        assertEquals(List.of(B), ids(store.changedAfter(0, 1)));
        assertEquals(List.of(), store.changedAfter(4, 50));
    }

    @Test
    void aStalePublisherCannotWrite() {
        var old = store.claim();
        store.claim();

        assertThrows(StalePublisherException.class, () -> old.publish(List.of(building(A, 0))));
        assertThrows(StalePublisherException.class, () -> old.publishTracked(List.of(tracked(building(A, 0)))));
        assertThrows(StalePublisherException.class, () -> old.heartbeat(status(0)));
        assertThrows(StalePublisherException.class, () -> old.endLost(Set.of(), START));

        assertEquals(0, store.currentRevision());
        assertEquals(List.of(), store.latest(50));
        assertEquals(Optional.empty(), store.statusJson());
    }

    @Test
    void keepsHistoryForPhaseAndLevelChangesAndOncePerMinute() throws SQLException {
        var publisher = store.claim();

        publisher.publish(List.of(sample(A, Level.MOVE, Phase.BUILDING, 0, 0)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.BUILDING, 0, 10)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 20)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 30)));
        publisher.publish(List.of(sample(A, Level.MOVE, Phase.PEAKING, 0, 85)));

        assertEquals("0 20 85", historyOffsets());

        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 90)));
        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 149)));
        publisher.publish(List.of(sample(A, Level.ALERT, Phase.PEAKING, 0, 150)));

        assertEquals("0 20 85 90 150", historyOffsets());
        assertEquals("1 3 5 6 8", query("select string_agg(revision::text, ' ' order by revision)"
                + " from event_revision where body ->> 'revision' = revision::text"));
    }

    @Test
    void historyIsKeptForEachEventSeparately() throws SQLException {
        var publisher = store.claim();

        publisher.publish(List.of(building(A, 0), building(B, 0), building(A, 10)));

        assertEquals("2", query("select count(*) from event_revision"));
    }

    @Test
    void returnsStoredJsonUnchangedInMeaning() throws SQLException {
        store.claim().publish(List.of(building(A, 0)));
        execute("""
                update event set body = body || '{"phase":"exploding","addedLater":1}'::jsonb""");

        for (var events : List.of(store.latest(50), store.changedAfter(0, 50))) {
            var body = EventJson.mapper().readTree(events.get(0).json());
            assertEquals("exploding", body.get("phase").asString());
            assertEquals(1, body.get("addedLater").asInt());
        }
    }

    @Test
    void statusIsEmptyBeforeTheFirstHeartbeat() {
        assertEquals(Optional.empty(), store.statusJson());
    }

    @Test
    void aHeartbeatReplacesTheStatus() {
        var publisher = store.claim();
        publisher.heartbeat(status(0));
        publisher.heartbeat(status(10));

        String json = store.statusJson().orElseThrow();

        assertEquals(status(10), EventJson.mapper().readValue(json, ScannerStatus.class));
        assertEquals(0, store.currentRevision());
    }

    @Test
    void aFailedPublishWritesNothing() throws SQLException {
        var publisher = store.claim();
        // PostgreSQL cannot store a NUL character, so the second event fails after the first is written.
        Event unstorable = EventSamples.pump(B, "A\u0000B", Level.MOVE, Phase.BUILDING, START, START);

        assertThrows(StoreException.class, () -> publisher.publish(List.of(building(A, 0), unstorable)));

        assertEquals(0, store.currentRevision());
        assertEquals(List.of(), store.latest(50));
        assertEquals("0", query("select count(*) from event_revision"));
    }

    @Test
    void whatThePageShowsComesWithItsStartAndWhetherItIsStillShown() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0), building(B, 10)));
        publisher.publish(List.of(EventSamples.merged(A, "AAA", START, START.plusSeconds(20))));

        var changed = store.changedAfter(0, 10);

        assertEquals(List.of(true, false), changed.stream().map(PageEvent::onPage).toList());
        assertEquals(EventJson.readEvent(changed.get(0).json()).startedAt(), changed.get(0).startedAt());
    }

    @Test
    void aStalePublisherWritesNothing() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        store.claim();

        assertThrows(StalePublisherException.class, () -> publisher.publish(List.of(building(A, 10))));

        assertEquals(1, store.currentRevision());
    }

    @Test
    void writingNeedsOnlyOneConnection() throws SQLException {
        var publisher = store.claim();
        Connection busy = pool.getConnection();
        try (busy) {
            publisher.publish(List.of(building(A, 0)));
            publisher.heartbeat(status(0));
        }
        assertEquals(1, store.currentRevision());
    }

    @Test
    void aDatabaseFailureIsAStoreException() {
        TestDatabase.cutOff(url);

        assertThrows(StoreException.class, () -> store.currentRevision());
        assertThrows(StoreException.class, () -> store.claim());
    }

    @Test
    void memoryComesBack() {
        var publisher = store.claim();
        var event = EventSamples.pump(A, "\u5e01\u5b89", Level.ALERT, Phase.PEAKING, START, START.plusSeconds(90));
        var full = new EventMemory("\u5e01\u5b89USDT",
                Map.of("\u5e01\u5b89USDT", 1.234e-9, "\u5e01\u5b89BTC", 0.1 + 0.2),
                1.5e-9, 12_345_678.9, 1_000, 2_000, 3_000, Map.of("BTC", 100_000.5, "\u00c9TH", 4_000.0),
                7.5, 9.25, 4_000, new Extreme(1.5e-9, 5_000, false), new Extreme(1.0e-9, 6_000, true), true,
                "bybit", "\u5e01\u5b89");
        var byPrice = memory("ABCUSDT");

        var published = publisher.publishTracked(List.of(
                new TrackedEvent(event, full), new TrackedEvent(building(B, 100), byPrice)));

        assertEquals(List.of(1L, 2L), published.stream().map(Event::revision).toList());
        assertEquals(List.of(new TrackedEvent(published.get(0), full), new TrackedEvent(published.get(1), byPrice)),
                store.resumable(START));
    }

    @Test
    void anUpdateReplacesTheMemory() {
        var publisher = store.claim();
        publisher.publishTracked(List.of(tracked(building(A, 0))));

        var published = publisher.publishTracked(List.of(new TrackedEvent(building(A, 10), memory("ABCBTC"))));

        assertEquals(List.of(new TrackedEvent(published.get(0), memory("ABCBTC"))),
                store.resumable(START));
    }

    @Test
    void memoryStaysPrivate() throws SQLException {
        var publisher = store.claim();
        publisher.publishTracked(List.of(tracked(building(A, 0))));

        for (var events : List.of(store.latest(50), store.changedAfter(0, 50))) {
            assertEquals(EventJson.write(building(A, 0).withRevision(1)),
                    EventJson.write(EventJson.readEvent(events.get(0).json())));
            assertFalse(events.get(0).json().contains("leadSymbol"), events.get(0).json());
        }
        assertEquals("0", query("select count(*) from event_revision where body::text like '%leadSymbol%'"));
    }

    @Test
    void endedLongAgoIsNotResumed() {
        store.claim().publishTracked(List.of(
                tracked(sample(A, Level.MOVE, Phase.OVER, 0, 10)),
                tracked(sample(B, Level.MOVE, Phase.OVER, 0, 12))));

        assertEquals(List.of(B), resumableIds(START.plusSeconds(11)));
        assertEquals(List.of(A, B), resumableIds(START));
        assertEquals(List.of(), resumableIds(START.plusSeconds(12)));
    }

    @Test
    void anOpenEventIsResumedHoweverOld() {
        store.claim().publishTracked(List.of(tracked(building(A, 0))));

        assertEquals(List.of(A), resumableIds(START.plusSeconds(1_000_000)));
    }

    @Test
    void eventsOfEveryExchangeAreResumed() throws SQLException {
        store.claim().publishTracked(List.of(tracked(building(A, 0)), tracked(building(B, 10))));
        onlyOn(B, "bybit");

        assertEquals(List.of(A, B), resumableIds(START));
    }

    @Test
    void anEventWithoutMemoryIsNotResumed() {
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        publisher.publishTracked(List.of(tracked(building(B, 0))));

        assertEquals(List.of(B), resumableIds(START));
    }

    @Test
    void oneUnreadableMemoryIsSkipped() throws SQLException {
        var good = EventJson.write(memory("ABCUSDT"));
        var unreadable = List.of(
                "[1]",
                "{}",
                good.replace("\"peakPrice\":1.2", "\"peakPrice\":\"secret\""),
                // A number that is missing must not be taken as 0.
                good.replace("\"pastStartMs\":-1,", ""),
                // The lead has no start price.
                good.replace("\"leadSymbol\":\"ABCUSDT\"", "\"leadSymbol\":\"ABCBTC\""));
        var publisher = store.claim();
        publisher.publishTracked(List.of(tracked(building(B, 0))));
        var ids = new ArrayList<UUID>();
        for (int i = 0; i < unreadable.size(); i++) {
            assertNotEquals(good, unreadable.get(i));
            ids.add(new UUID(1, i));
            publisher.publishTracked(List.of(tracked(building(ids.get(i), 0))));
            execute("update event set memory = '" + unreadable.get(i) + "' where id = '" + ids.get(i) + "'");
        }

        var warnings = warningsWhile(() -> assertEquals(List.of(B), resumableIds(START)));

        assertEquals(unreadable.size(), warnings.size(), warnings.toString());
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i).toString();
            assertEquals(1, warnings.stream().filter(line -> line.contains(id)).count(), warnings.toString());
        }
        assertFalse(String.join("\n", warnings).contains("{"), warnings.toString());
        assertFalse(String.join("\n", warnings).contains("secret"), warnings.toString());
    }

    @Test
    void anEventThatCannotBeReadIsSkipped() throws SQLException {
        store.claim().publishTracked(List.of(tracked(building(A, 0)), tracked(building(B, 0))));
        execute("update event set body = body || '{\"phase\":\"exploding\"}'::jsonb where id = '" + A + "'");

        var warnings = warningsWhile(() -> assertEquals(List.of(B), resumableIds(START)));

        assertEquals(List.of("Cannot go on with event " + A + ": InvalidFormatException"), warnings);
    }

    @Test
    void aNewerMemoryWithMoreInItIsRead() throws SQLException {
        store.claim().publishTracked(List.of(tracked(building(A, 0))));
        execute("update event set memory = memory || '{\"addedLater\":1}'::jsonb");

        assertEquals(memory("ABCUSDT"), store.resumable(START).get(0).memory());
    }

    @Test
    void thePreviousVersionCanStillWrite() throws SQLException {
        // The statement of version 2 of the scanner, which knows nothing of the memory.
        execute("""
                insert into event (id, revision, coin, level, phase, started_at, updated_at, on_page, body)
                values ('%s', 1, 'ABC', 'move', 'building', now(), now(), true, '{}')
                on conflict (id) do update set
                  revision = excluded.revision, coin = excluded.coin, level = excluded.level,
                  phase = excluded.phase, started_at = excluded.started_at,
                  updated_at = excluded.updated_at, on_page = excluded.on_page, body = excluded.body
                """.formatted(A));

        assertEquals("1", query("select count(*) from event where memory is null"));
    }

    @Test
    void openEventsThatNobodyGoesOnWithEnd() throws SQLException {
        UUID unreadable = new UUID(1, 1);
        UUID newer = new UUID(1, 2);
        UUID over = new UUID(1, 3);
        var publisher = store.claim();
        publisher.publish(List.of(building(A, 0)));
        publisher.publishTracked(List.of(tracked(building(B, 0)), tracked(building(unreadable, 0)),
                tracked(building(newer, 0)), tracked(sample(over, Level.MOVE, Phase.OVER, 0, 10))));
        execute("update event set memory = '{}' where id = '" + unreadable + "'");
        execute("update event set phase = 'exploding', body = body || '{\"phase\":\"exploding\",\"addedLater\":1}'"
                + " where id = '" + newer + "'");
        Instant now = START.plusSeconds(100);

        assertEquals(3, publisher.endLost(Set.of(B), now));
        assertEquals(0, publisher.endLost(Set.of(B), now));

        var ended = store.changedAfter(5, 50);
        assertEquals(Set.of(A, unreadable, newer), Set.copyOf(ids(ended)));
        assertEquals(List.of(6L, 7L, 8L), ended.stream().map(PageEvent::revision).toList());
        for (PageEvent stored : ended) {
            Event event = EventJson.readEvent(stored.json());
            Event before = building(stored.id(), 0);
            // Every other field is as it was, so the page can read it as before.
            assertEquals(new Event(before.id(), stored.revision(), before.coin(), before.level(), Phase.OVER,
                    before.direction(), before.headline(), before.startedAt(), before.detectedAt(),
                    before.alertedAt(), now, now, EndReason.DATA_LOST, before.startPrice(),
                    before.price(), before.priceChangePct(),
                    before.peakPriceChangePct(), before.volumeMultiple(), before.windowSeconds(),
                    before.buySharePct(), before.strength(), before.venues(), before.market(),
                    before.chartUrl(), before.listedAt(), false), event);
        }
        // Written as the page expects, except for the order of the fields.
        assertEquals("over data_lost 2026-12-25T10:01:40Z 2026-12-25T10:01:40Z", query("select concat_ws(' ',"
                + " body ->> 'phase', body ->> 'endReason', body ->> 'endedAt', body ->> 'updatedAt')"
                + " from event where id = '" + A + "'"));
        assertEquals("1", query("select body ->> 'addedLater' from event where id = '" + newer + "'"));
        assertEquals("3", query("select count(*) from event_revision where body ->> 'endReason' = 'data_lost'"));
        assertEquals(List.of(B, over), resumableIds(START));
        assertEquals(5, store.latest(50).size());
    }

    @Test
    void endLostEndsThoseOfEveryExchange() throws SQLException {
        UUID other = new UUID(1, 1);
        var publisher = store.claim();
        publisher.publishTracked(List.of(tracked(building(A, 0)), tracked(building(B, 0)),
                tracked(building(other, 0))));
        onlyOn(B, "bybit");
        // One that no scanner watches now.
        onlyOn(other, "kraken");

        assertEquals(3, publisher.endLost(Set.of(), START.plusSeconds(100)));

        assertEquals("3", query("select count(*) from event where phase = 'over' and memory is null"));
    }

    @Test
    void aMergedEventLeavesThePage() {
        var publisher = store.claim();
        publisher.publishTracked(List.of(tracked(building(A, 0)), tracked(building(B, 0))));

        publisher.publishTracked(List.of(tracked(EventSamples.merged(A, "ABC", START, START.plusSeconds(10)))));

        assertEquals(List.of(B), ids(store.latest(50)));
        assertEquals(List.of(A), ids(store.changedAfter(2, 50)));
    }

    @Test
    void readsMemoryOfTheVersionBefore() throws SQLException {
        store.claim().publishTracked(List.of(tracked(building(A, 0))));
        execute("update event set memory = memory - 'exchange' - 'ticker'");

        assertEquals("0", query("select count(*) from event where memory ?? 'exchange' or memory ?? 'ticker'"));
        assertEquals(memory("ABCUSDT"), store.resumable(START).getFirst().memory());
    }

    @Test
    void linksComeBack() {
        var publisher = store.claim();
        var chinese = link("\u5e01\u5b89", START);
        var plain = new CoinLink("ABC", "binance", "bybit", START.plusMillis(1_234), 1.234e-9, 0.1 + 0.2);

        publisher.link(chinese);
        publisher.link(plain);

        assertEquals(List.of(plain, chinese), store.coinLinks());
    }

    @Test
    void linkingAgainKeepsTheFirst() {
        store.claim().link(link("ABC", START));

        store.claim().link(new CoinLink("ABC", "binance", "bybit", START.plusSeconds(60), 3, 4));

        assertEquals(List.of(link("ABC", START)), store.coinLinks());
    }

    @Test
    void aStalePublisherCannotLink() {
        var old = store.claim();
        store.claim();

        assertThrows(StalePublisherException.class, () -> old.link(link("ABC", START)));

        assertEquals(List.of(), store.coinLinks());
    }

    @Test
    void aLinkNamesItsExchangesInOrder() {
        var publisher = store.claim();
        var backwards = new CoinLink("ABC", "bybit", "binance", START, 1, 1);

        assertThrows(StoreException.class, () -> publisher.link(backwards));
    }

    private static CoinLink link(String ticker, Instant joinedAt) {
        return new CoinLink(ticker, "binance", "bybit", joinedAt, 1, 2);
    }

    /** As if the event had been seen on this exchange only. */
    private void onlyOn(UUID id, String exchange) throws SQLException {
        execute("update event set body = jsonb_set(body, '{venues}', '[{\"exchange\":\"" + exchange
                + "\",\"pair\":\"ABCUSDT\",\"priceChangePct\":1,\"url\":\"x\"}]') where id = '" + id + "'");
    }

    private List<UUID> resumableIds(Instant endedAfter) {
        return store.resumable(endedAfter).stream().map(t -> t.event().id()).toList();
    }

    private static TrackedEvent tracked(Event event) {
        return new TrackedEvent(event, memory("ABCUSDT"));
    }

    private static EventMemory memory(String lead) {
        return new EventMemory(lead, Map.of(lead, 1.0), 1.2, 0, 1_000, 2_000,
                EventMemory.NOT_INTERRUPTED, Map.of(), 1, 2, EventMemory.NOT_PAST_START, null, null, false,
                null, null);
    }

    private static List<String> warningsWhile(Runnable work) {
        var lines = new ArrayList<String>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(MessageFormat.format(record.getMessage(), record.getParameters())
                        + (record.getThrown() == null ? "" : " " + record.getThrown()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(EventStore.class.getName());
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        try {
            work.run();
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(true);
        }
        return lines;
    }

    private static Event building(UUID id, int updatedAfter) {
        return sample(id, Level.MOVE, Phase.BUILDING, 0, updatedAfter);
    }

    private static Event sample(UUID id, Level level, Phase phase, int startedAfter, int updatedAfter) {
        return EventSamples.pump(id, "ABC", level, phase,
                START.plusSeconds(startedAfter), START.plusSeconds(updatedAfter));
    }

    private static ScannerStatus status(int after) {
        return new ScannerStatus(START.plusSeconds(after), 500,
                List.of(new ExchangeStatus("binance", true)));
    }

    private static List<UUID> ids(List<PageEvent> events) {
        return events.stream().map(PageEvent::id).toList();
    }

    private String historyOffsets() throws SQLException {
        return query("select string_agg(extract(epoch from at - timestamptz '" + START + "')::int::text,"
                + " ' ' order by revision) from event_revision");
    }

    private String query(String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection connection = Database.connect(url);
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}

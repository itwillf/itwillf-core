package com.itwillf.store;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BarStoreTest {

    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Bar BAR = new Bar(1.5, 2.5, 0.5, 2.0, 1024.0, 0.25, 3);
    private static final Instant TEN = Instant.parse("2026-12-25T10:00:00Z");
    private static final Duration DAY = Duration.ofDays(1);

    private String url;
    private HikariDataSource pool;
    private BarStore store;

    @BeforeEach
    void openStore() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 2);
        store = new BarStore(pool);
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    @Test
    void readsBackWhatWasWritten() {
        store.put(minute(TEN.plusSeconds(120), 0, 6));
        store.put(minute(TEN, 0, 6));
        store.put(minute(TEN.plusSeconds(60), 0, 3));
        store.put(new BarChunk("bybit", 10, TEN.toEpochMilli(), Map.of()));
        store.put(new BarChunk("binance", 60, TEN.toEpochMilli(), Map.of()));

        var read = store.read("binance", 10, TEN, TEN.plusSeconds(120));

        assertEquals(List.of(TEN, TEN.plusSeconds(60)), starts(read));
        assertEquals("XXX...", known(read.get(1)));
        assertEquals(BAR, read.get(1).bar(BTC, 0));
        assertEquals("binance", read.get(1).exchange());
        assertEquals(10, read.get(1).barSeconds());
    }

    @Test
    void writingTwiceIsHarmless() throws SQLException {
        // Not exact as a float, so the stored bar differs a little from the one written again.
        var bar = new Bar(0.1, 0.3, 0.1, 0.2, 0.7, 1.1, 3);
        var chunk = new BarChunk("binance", 10, TEN.toEpochMilli(),
                Map.of(BTC, new Bar[] {bar, bar, null, null, null, null}));
        store.put(chunk);
        String before = query("select xmin || ' ' || md5(body) from bar_chunk");

        store.put(chunk);

        // The same xmin: nothing was written, so nothing is left for vacuum.
        assertEquals(before, query("select xmin || ' ' || md5(body) from bar_chunk"));
        assertEquals("1", query("select count(*) from bar_chunk"));
    }

    @Test
    void aSecondWriteFillsHoles() {
        store.put(minute(TEN, 0, 3));
        store.put(minute(TEN, 3, 6));

        assertEquals("XXXXXX", known(store.read("binance", 10, TEN, TEN.plusSeconds(60)).getFirst()));
    }

    @Test
    void twoWritersAtOnceLoseNothing() throws Exception {
        int rounds = 50;
        for (int i = 0; i < rounds; i += 2) {
            // Here both writers update; in the other rounds one of them inserts.
            store.put(minute(TEN.plusSeconds(60L * i), 0, 0));
        }
        var together = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var writers = IntStream.range(0, 2).mapToObj(writer -> threads.submit(() -> {
                for (int i = 0; i < rounds; i++) {
                    together.await(30, TimeUnit.SECONDS);
                    store.put(minute(TEN.plusSeconds(60L * i), writer * 3, writer * 3 + 3));
                }
                return null;
            })).toList();
            for (var writer : writers) {
                writer.get(60, TimeUnit.SECONDS);
            }
        }

        var read = store.read("binance", 10, TEN, TEN.plus(DAY));
        assertEquals(rounds, read.size());
        for (BarChunk chunk : read) {
            assertEquals("XXXXXX", known(chunk));
        }
    }

    @Test
    void rollUpWritesFinishedHoursOnly() {
        for (int i = 0; i < 60; i++) {
            if (i != 30) {
                store.put(minute(TEN.plusSeconds(60L * i), 0, 6));
            }
        }
        store.put(minute(at("11:00"), 0, 6));

        store.rollUp("binance", at("11:04"));
        assertEquals(List.of(), hours());

        store.rollUp("binance", at("11:05"));
        var hours = hours();
        assertEquals(List.of(TEN), starts(hours));
        assertEquals("X".repeat(30) + "." + "X".repeat(29), known(hours.getFirst()));
        assertEquals(18, hours.getFirst().bar(BTC, 0).trades());
    }

    @Test
    void rollUpCatchesUpAfterAnOutage() {
        Instant first = TEN.minus(DAY.multipliedBy(2));
        for (int hour = 0; hour < 48; hour++) {
            store.put(minute(first.plus(Duration.ofHours(hour)), 0, 6));
        }

        store.rollUp("binance", TEN.plusSeconds(300));

        assertEquals(IntStream.range(0, 48).mapToObj(hour -> first.plus(Duration.ofHours(hour))).toList(),
                starts(hours()));
    }

    @Test
    void rollUpTakesInAMinuteThatArrivedLate() {
        store.put(minute(TEN, 0, 6));
        store.rollUp("binance", at("11:05"));
        assertNull(hours().getFirst().bar(BTC, 30));

        store.put(minute(at("10:30"), 0, 6));
        store.rollUp("binance", at("12:05"));

        assertEquals(18, hours().getFirst().bar(BTC, 30).trades());
        assertEquals(18, hours().getFirst().bar(BTC, 0).trades());
    }

    @Test
    void rollUpKeepsToItsExchange() {
        store.put(new BarChunk("bybit", 10, TEN.toEpochMilli(), Map.of()));

        store.rollUp("binance", at("11:05"));

        assertEquals(List.of(), store.read("bybit", 60, TEN, TEN.plus(DAY)));
        assertEquals(List.of(), hours());
    }

    @Test
    void aDamagedBlockDoesNotHoldUpOtherHours() throws SQLException {
        store.put(minute(TEN, 0, 6));
        execute("update bar_chunk set body = '\\x01ff'");
        store.put(minute(at("11:00"), 0, 6));

        assertThrows(IllegalArgumentException.class, () -> store.rollUp("binance", at("12:05")));

        assertEquals(List.of(at("11:00")), starts(hours()));
    }

    @Test
    void aDatabaseFailureIsAStoreException() {
        TestDatabase.cutOff(url);

        assertThrows(StoreException.class, () -> store.put(minute(TEN, 0, 6)));
    }

    private List<BarChunk> hours() {
        return store.read("binance", 60, TEN.minus(DAY.multipliedBy(5)), TEN.plus(DAY));
    }

    private static Instant at(String time) {
        return Instant.parse("2026-12-25T" + time + ":00Z");
    }

    /** A minute in which the 10 s bars from {@code from} until {@code to} are known. */
    private static BarChunk minute(Instant start, int from, int to) {
        var bars = new Bar[6];
        for (int i = from; i < to; i++) {
            bars[i] = BAR;
        }
        return new BarChunk("binance", 10, start.toEpochMilli(), Map.of(BTC, bars));
    }

    private static List<Instant> starts(List<BarChunk> chunks) {
        return chunks.stream().map(chunk -> Instant.ofEpochMilli(chunk.startMs())).toList();
    }

    /** One character for each bar: X if known. */
    private static String known(BarChunk chunk) {
        var known = new StringBuilder();
        for (int i = 0; i < (chunk.barSeconds() == 10 ? 6 : 60); i++) {
            known.append(chunk.bar(BTC, i) == null ? '.' : 'X');
        }
        return known.toString();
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

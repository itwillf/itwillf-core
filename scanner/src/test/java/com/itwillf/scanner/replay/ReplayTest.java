package com.itwillf.scanner.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.ScannerApplication;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.testing.TestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** From stored bars to events. */
class ReplayTest {

    private static final long MINUTE_MS = 60_000;
    private static final long HOUR_MS = 60 * MINUTE_MS;
    /** The start of an hour, from which on it is replayed. */
    private static final long START = 1_800_000_000_000L;
    private static final Instrument BTC = pair("BTC");
    private static final Instrument COIN = pair("币安COIN");
    private static final Instrument NEW = pair("NEW");
    /** Dollars in 10 s. */
    private static final double VOLUME = 6_000;

    @TempDir
    private Path directory;

    private final String url = TestDatabase.freshUrl();
    private final HikariDataSource pool = Database.open(url, 1);
    private final BarStore store = new BarStore(pool);
    private final Random random = new Random(1);

    @AfterEach
    void close() {
        pool.close();
    }

    private static Instrument pair(String base) {
        return new Instrument("binance", base + "USDT", base, "USDT");
    }

    @Test
    void aPumpInTenSecondBars() throws Exception {
        past(START, BTC, COIN);
        minutes(START, 60, 30, BTC, COIN);

        Map<String, String> event = only(replay(10, START, START + HOUR_MS));

        // As ScenarioTest has it from single trades: found within 15 s, and here up to a bar later.
        assertEquals("币安COIN", event.get("coin"));
        assertEquals("ALERT", event.get("level"));
        assertEquals("UP", event.get("direction"));
        assertEquals("QUIET", event.get("end_reason"));
        assertEquals(10, Double.parseDouble(event.get("peak_change_pct")), 0.7);
        long pumpAt = START / 1_000 + 30 * 60;
        long detected = Instant.parse(event.get("detected_at")).getEpochSecond();
        assertTrue(detected > pumpAt && detected <= pumpAt + 25, () -> "" + (detected - pumpAt));
        long started = Instant.parse(event.get("started_at")).getEpochSecond();
        assertEquals(pumpAt, started, 10);
        assertEquals("0", query("select count(*) from event"));
        assertEquals("0", query("select count(*) from publisher where number > 0"));
    }

    @Test
    void aPumpInMinuteBars() throws Exception {
        past(START, BTC, COIN);
        minutes(START, 60, 30, BTC, COIN);
        store.put(BarChunk.hour(START, store.read("binance", 10,
                Instant.ofEpochMilli(START), Instant.ofEpochMilli(START + HOUR_MS))));

        Map<String, String> event = only(replay(60, START, START + HOUR_MS));

        assertEquals("UP", event.get("direction"));
        assertTrue(Integer.parseInt(event.get("window_s")) >= 60, () -> "" + event);
        long detected = Instant.parse(event.get("detected_at")).getEpochSecond();
        assertEquals(START / 1_000 + 31 * 60, detected);
    }

    @Test
    void theSameBarsGiveTheSameEvents() throws Exception {
        past(START, BTC, COIN);
        minutes(START, 60, 30, BTC, COIN);

        assertEquals(replay(10, START, START + HOUR_MS), replay(10, START, START + HOUR_MS));
    }

    @Test
    void aJumpAcrossMissingMinutesIsNoMove() throws Exception {
        past(START, BTC, COIN);
        minutes(START, 30, -1, BTC, COIN);
        // The prices after this time are 10% higher.
        put(START + 40 * MINUTE_MS, 20, 1.1, Set.of(), BTC, COIN);

        assertEquals(List.of(), replay(10, START, START + HOUR_MS));
    }

    @Test
    void aJumpAcrossAnUnknownBarIsNoMove() throws Exception {
        past(START, BTC, COIN);
        minutes(START, 30, -1, BTC, COIN);
        put(START + 30 * MINUTE_MS, 1, 1, Set.of(COIN), BTC, COIN);
        put(START + 31 * MINUTE_MS, 29, 1.1, Set.of(), COIN);

        assertEquals(List.of(), replay(10, START, START + HOUR_MS).stream()
                .filter(event -> event.get("coin").equals("币安COIN")).toList());
    }

    @Test
    void withoutItsPastDayAPairIsNotEvaluated() throws Exception {
        past(START, BTC);
        // Unknown, not absent: it was watched, but nobody knows its day.
        for (int hour = 1; hour <= 25; hour++) {
            store.put(new BarChunk("binance", 60, START - hour * HOUR_MS, Map.of(COIN, new Bar[60])));
        }
        store.put(onlyLastHour(COIN));
        minutes(START, 60, 30, BTC, COIN);

        assertEquals(List.of(), replay(10, START, START + HOUR_MS));
    }

    @Test
    void aPairThatAppearsWhileOthersAreKnownIsNew() throws Exception {
        past(START, BTC);
        minutes(START, 10, -1, BTC);
        minutes(START + 10 * MINUTE_MS, 50, 30, BTC, NEW);

        Map<String, String> event = only(replay(10, START, START + HOUR_MS));

        assertEquals("NEW", event.get("coin"));
        assertEquals(Instant.ofEpochMilli(START + 10 * MINUTE_MS).toString(), event.get("listed_at"));
    }

    /** The detection forgets a pair only after a day, so it need not be told of it again. */
    @Test
    void aNewListingThatMissesAMinuteIsStillNew() throws Exception {
        past(START, BTC);
        minutes(START, 10, -1, BTC);
        minutes(START + 10 * MINUTE_MS, 5, -1, BTC, NEW);
        minutes(START + 15 * MINUTE_MS, 1, -1, BTC);
        minutes(START + 16 * MINUTE_MS, 44, 24, BTC, NEW);

        Map<String, String> event = only(replay(10, START, START + HOUR_MS));

        assertEquals("NEW", event.get("coin"));
        assertEquals(Instant.ofEpochMilli(START + 10 * MINUTE_MS).toString(), event.get("listed_at"));
    }

    /** By then the detection has forgotten it. */
    @Test
    void aPairThatWasAwayForMoreThanADayIsEvaluatedAgain() throws Exception {
        past(START, BTC, COIN);
        long backAt = START + 30 * HOUR_MS;
        for (int hour = 0; hour < 56; hour++) {
            long at = START + hour * HOUR_MS;
            Map<Instrument, Bar[]> bars = new HashMap<>();
            bars.put(BTC, bars(60, 1, 6 * VOLUME));
            if (hour == 0 || at >= backAt) {
                bars.put(COIN, bars(60, hour < 55 ? 1 : 1.1, hour == 55 ? 100 * VOLUME : 6 * VOLUME));
            }
            store.put(new BarChunk("binance", 60, at, bars));
        }

        Map<String, String> event = only(replay(60, START, START + 56 * HOUR_MS));

        assertEquals("币安COIN", event.get("coin"));
        assertEquals("", event.get("listed_at"));
    }

    // The command

    @Test
    void printsTheReportAndNothingElse() throws Exception {
        long from = Math.floorDiv(System.currentTimeMillis(), HOUR_MS) * HOUR_MS - 24 * HOUR_MS;
        past(from, BTC, COIN);
        minutes(from, 60, 30, BTC, COIN);
        Path csv = directory.resolve("events.csv");

        Result result = command("--days=1", "--bars=10", "--out=" + csv, "--itwillf.detection.page-bar=5");

        assertEquals(0, result.exitCode, result.output + result.errors);
        assertTrue(result.output.startsWith("Events from "), result.output);
        assertTrue(result.output.contains("🔺 Unusual buying on 币安COIN"), result.output);
        assertEquals(2, Files.readAllLines(csv).size());
        assertEquals("0", query("select count(*) from event"));
    }

    @Test
    void aWrongOptionFails() throws Exception {
        for (String option : new String[] {"--dais=1", "--days=0", "--bars=30", "--itwillf.detection.page-baar=7"}) {
            Result result = command(option.startsWith("--days") ? new String[] {option}
                    : new String[] {"--days=1", option});

            assertEquals(1, result.exitCode, option);
            assertTrue(result.errors.contains("The replay failed"), result.errors);
            assertFalse(result.output.contains("Events from"), result.output);
        }
    }

    private record Result(int exitCode, String output, String errors) {
    }

    private Result command(String... args) throws IOException, InterruptedException {
        Path output = Files.createTempFile(directory, "replay", ".out");
        Path errors = Files.createTempFile(directory, "replay", ".err");
        List<String> line = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ScannerApplication.class.getName(), "replay"));
        line.addAll(Arrays.asList(args));
        var command = new ProcessBuilder(line).redirectOutput(output.toFile()).redirectError(errors.toFile());
        command.environment().put("DATABASE_URL", url);
        // As on a server without a locale.
        command.environment().put("LC_ALL", "C");
        Process process = command.start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "still running");
        } finally {
            process.destroyForcibly();
        }
        return new Result(process.exitValue(), Files.readString(output), Files.readString(errors));
    }

    // What is stored

    /** One-minute bars of 25 hours before this time. */
    private void past(long untilMs, Instrument... pairs) {
        for (int hour = 1; hour <= 25; hour++) {
            Map<Instrument, Bar[]> bars = new HashMap<>();
            for (Instrument pair : pairs) {
                bars.put(pair, bars(60, 1, 6 * VOLUME));
            }
            store.put(new BarChunk("binance", 60, untilMs - hour * HOUR_MS, bars));
        }
    }

    private BarChunk onlyLastHour(Instrument pair) {
        return new BarChunk("binance", 60, START - HOUR_MS, Map.of(pair, bars(60, 1, 6 * VOLUME)));
    }

    /**
     * Minutes of 10 s bars. The last pair gains 10% within the minute that starts {@code pumpAt}
     * minutes after the first one, on a lot of volume.
     *
     * @param pumpAt -1 for never
     */
    private void minutes(long fromMs, int count, int pumpAt, Instrument... pairs) {
        for (int minute = 0; minute < count; minute++) {
            Map<Instrument, Bar[]> bars = new HashMap<>();
            for (Instrument pair : pairs) {
                bars.put(pair, bars(6, 1, VOLUME));
            }
            if (pumpAt >= 0 && minute >= pumpAt) {
                Bar[] risen = bars(6, 1.09, VOLUME);
                if (minute == pumpAt) {
                    for (int i = 0; i < 6; i++) {
                        double price = 100 * (1 + 0.1 * (i + 1) / 6);
                        risen[i] = new Bar(price, price, price, price, 12 * VOLUME, 3 * VOLUME, 100);
                    }
                }
                bars.put(pairs[pairs.length - 1], risen);
            }
            store.put(new BarChunk("binance", 10, fromMs + minute * MINUTE_MS, bars));
        }
    }

    private void put(long fromMs, int count, double risen, Set<Instrument> unknown, Instrument... pairs) {
        for (int minute = 0; minute < count; minute++) {
            Map<Instrument, Bar[]> bars = new HashMap<>();
            for (Instrument pair : pairs) {
                bars.put(pair, unknown.contains(pair) ? new Bar[6] : bars(6, risen, VOLUME));
            }
            store.put(new BarChunk("binance", 10, fromMs + minute * MINUTE_MS, bars));
        }
    }

    private Bar[] bars(int count, double risen, double volume) {
        Bar[] bars = new Bar[count];
        for (int i = 0; i < count; i++) {
            double price = 100 * risen * (1 + 0.0005 * random.nextGaussian());
            double traded = volume * (0.7 + 0.6 * random.nextDouble());
            bars[i] = new Bar(price, price, price, price, traded / 2, traded / 2, 30);
        }
        return bars;
    }

    // What comes out

    private List<Map<String, String>> replay(int barSeconds, long fromMs, long toMs) throws IOException {
        var report = new ReplayReport();
        new Replay(store, barSeconds, ReplayOptions.parse(new String[0], Set.of()).settings(), report)
                .run(fromMs, toMs);
        Path file = directory.resolve("events.csv");
        report.write(file);
        List<String> lines = Files.readAllLines(file);
        String[] names = lines.getFirst().split(",");
        List<Map<String, String>> events = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] values = line.split(",", -1);
            Map<String, String> event = new HashMap<>();
            for (int i = 0; i < names.length; i++) {
                event.put(names[i], values[i]);
            }
            events.add(event);
        }
        return events;
    }

    private static Map<String, String> only(List<Map<String, String>> events) {
        assertEquals(1, events.size(), () -> "" + events);
        return events.getFirst();
    }

    private String query(String sql) throws Exception {
        try (var connection = Database.connect(url); var statement = connection.createStatement();
             var row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}

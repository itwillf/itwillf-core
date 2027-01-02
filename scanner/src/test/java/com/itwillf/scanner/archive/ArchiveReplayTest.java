package com.itwillf.scanner.archive;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.replay.Joins;
import com.itwillf.scanner.replay.ReplayOptions;
import com.itwillf.scanner.replay.ReplayReport;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** From files as the archives of the exchanges have them to events. */
class ArchiveReplayTest {

    private static final LocalDate FIRST = LocalDate.of(2026, 12, 25);
    private static final LocalDate SECOND = FIRST.plusDays(1);
    /** Seconds of the day. */
    private static final int PUMP = 10 * 3_600;
    private static final int LISTING = 6 * 3_600;

    private static final List<String> BINANCE = List.of("binance");
    private static final List<String> BOTH = List.of("binance", "bybit");

    @TempDir
    private Path directory;

    private HttpServer server;
    /** What the archive has, by path. */
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    /** How often each path is still to be answered with half of it. */
    private final Map<String, Integer> truncated = new ConcurrentHashMap<>();
    private final Map<String, Integer> requests = new ConcurrentHashMap<>();
    private final List<String> log = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();
            requests.merge(path, 1, Integer::sum);
            byte[] body = query != null ? listing(query).getBytes(StandardCharsets.UTF_8)
                    : path.startsWith("/spot/") && path.endsWith("/") ? directory(path) : files.get(path);
            if (body != null && truncated.merge(path, -1, Integer::sum) >= 0) {
                body = Arrays.copyOf(body, body.length / 2);
            }
            exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
            if (body != null) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Two pairs a page, as if the archive were large. */
    private String listing(String query) {
        String marker = query.replaceFirst(".*&marker=", "");
        List<String> prefixes = files.keySet().stream().filter(path -> path.startsWith("/data/"))
                .map(path -> path.substring(1).replaceFirst("/1s/.*", "/")).distinct().sorted()
                .filter(prefix -> prefix.compareTo(marker) > 0).toList();
        var xml = new StringBuilder("<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Prefix>"
                + "data/spot/daily/klines/</Prefix><IsTruncated>" + (prefixes.size() > 2) + "</IsTruncated>");
        prefixes.stream().limit(2).forEach(prefix ->
                xml.append("<CommonPrefixes><Prefix>").append(prefix).append("</Prefix></CommonPrefixes>"));
        return xml.append("</ListBucketResult>").toString();
    }

    /** A page as Bybit's archive has it. */
    private byte[] directory(String path) {
        var html = new StringBuilder("<html>\n<body>\n<h1>Directory listing for " + path + "</h1>\n<ul>\n");
        files.keySet().stream().filter(file -> file.startsWith(path))
                .map(file -> file.substring(path.length()).replaceFirst("/.*", "")).distinct().sorted()
                .forEach(name -> html.append("    \n        <li><a href=\"").append(name).append("\">")
                        .append(name).append("</a></li>\n"));
        return html.append("</ul>\n</body>\n</html>\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aPumpGivesOneEvent() throws Exception {
        archive();
        download().run(FIRST, SECOND);

        ReplayReport report = replay();

        List<Map<String, String>> events = events(report);
        assertEquals(1, events.size(), () -> "" + events);
        Map<String, String> event = events.getFirst();
        assertEquals("币安COIN", event.get("coin"));
        assertEquals("ALERT", event.get("level"));
        assertEquals("UP", event.get("direction"));
        assertEquals(10, Double.parseDouble(event.get("peak_change_pct")), 0.7);
        long detected = Instant.parse(event.get("detected_at")).getEpochSecond() - secondsUntil(SECOND);
        assertTrue(detected > PUMP && detected < PUMP + 20, () -> "" + detected);
        assertEquals("", event.get("listed_at"));
    }

    @Test
    void aPairWhoseFirstCandleIsInThePeriodIsNew() throws Exception {
        archive();
        put("NEWUSDT", SECOND, LISTING, PUMP);
        put("LATEUSDT", FIRST, LISTING, -1);
        put("LATEUSDT", SECOND, 0, LISTING - 3_600);
        download().run(FIRST, SECOND);

        Map<String, String> listed = new TreeMap<>();
        events(replay()).forEach(event -> listed.put(event.get("coin"), event.get("listed_at")));

        assertEquals(Map.of("币安COIN", "", "NEW", "2026-12-26T06:00:00Z", "LATE", "2026-12-25T06:00:00Z"),
                listed);
    }

    /** By then the detection has forgotten it. */
    @Test
    void aPairThatWasAwayForMoreThanADayIsEvaluatedAgain() throws Exception {
        for (int day = 0; day < 4; day++) {
            put("BTCUSDT", FIRST.plusDays(day), 0, -1);
            put("QUIETUSDT", FIRST.plusDays(day), 0, -1);
        }
        put("BACKUSDT", FIRST, 0, -1);
        put("BACKUSDT", SECOND, 0, -1);
        put("BACKUSDT", FIRST.plusDays(3), LISTING, PUMP);
        download(0).run(FIRST, FIRST.plusDays(3));

        List<Map<String, String>> events = events(replay(FIRST.plusDays(3)));

        assertEquals(List.of("BACK"), events.stream().map(event -> event.get("coin")).toList());
    }

    @Test
    void theSameFilesGiveTheSameReport() throws Exception {
        archive();
        download().run(FIRST, SECOND);

        assertEquals(text(replay()), text(replay()));
    }

    @Test
    void oneDayIsNotEnough() {
        assertThrows(IllegalArgumentException.class, () -> new ArchiveReplay(
                BINANCE, ReplayOptions.parse(new String[0], Set.of()).settings(), new ReplayReport(BINANCE), List.of())
                .run(directory, FIRST, FIRST));
    }

    @Test
    void keepsWhatTraded() throws Exception {
        put("AUSDT", FIRST, """
                1798156805000000,2.0,4.0,1.0,3.0,10,1798156805999999,30.5,7,4,12.5,0
                1798156806000000,3.0,3.0,3.0,3.0,0,1798156806999999,0,0,0,0,0
                1798156808000000,3.0,3.0,3.0,3.0,1,1798156808999999,3.0,1,0,0,0
                1798156809000000,3.0,3.0,3.0,3.0,0,1798156809999999,0,0,0,0,0
                """);
        download().run(FIRST, FIRST);

        try (ArchiveDay day = ArchiveDay.open(directory, "binance", FIRST)) {
            Instrument pair = new Instrument("binance", "AUSDT", "A", "USDT");
            assertEquals(List.of(new ArchiveDay.Pair(pair, 5, 9)), day.pairs());
            for (int second = 0; second < ArchiveDay.SECONDS; second++) {
                assertEquals(switch (second) {
                    case 5 -> Map.of(pair, new Bar(2, 4, 1, 3, 12.5, 18, 7));
                    case 8 -> Map.of(pair, new Bar(3, 3, 3, 3, 0, 3, 1));
                    default -> Map.of();
                }, day.next());
            }
        }
    }

    @Test
    void aTruncatedDownloadIsFetchedAgain() throws Exception {
        put("AUSDT", FIRST, 0, -1);
        String path = path("AUSDT", FIRST);
        truncated.put(path, 2);

        download().run(FIRST, FIRST);

        assertEquals(3, requests.get(path));
        try (ArchiveDay day = ArchiveDay.open(directory, "binance", FIRST)) {
            assertEquals(1, day.pairs().size());
        }
    }

    @Test
    void aWrongChecksumFails() {
        put("AUSDT", FIRST, 0, -1);
        put("BUSDT", FIRST, 0, -1);
        files.put(path("BUSDT", FIRST) + ".CHECKSUM", "00  BUSDT".getBytes(StandardCharsets.UTF_8));

        Exception failure = assertThrows(IOException.class, () -> download().run(FIRST, FIRST));

        assertTrue(failure.getMessage().contains("wrong checksum"), failure.getMessage());
        assertArrayEquals(new String[0], directory.toFile().list());
    }

    @Test
    void aDayThatIsThereIsNotFetchedAgain() throws Exception {
        put("AUSDT", FIRST, 0, -1);
        put("AUSDT", SECOND, 0, -1);
        download().run(FIRST, FIRST);
        requests.clear();

        download().run(FIRST, SECOND);

        assertFalse(requests.containsKey(path("AUSDT", FIRST)), () -> "" + requests);
        assertEquals(1, requests.get(path("AUSDT", SECOND)));
        requests.clear();
        download().run(FIRST, SECOND);
        assertEquals(Map.of(), requests);
    }

    @Test
    void aDayThatTheArchiveDoesNotHaveYetFails() {
        put("AUSDT", FIRST, 0, -1);

        assertThrows(IOException.class, () -> download().run(FIRST, SECOND));

        assertTrue(Files.exists(ArchiveDay.file(directory, "binance", FIRST)));
        assertFalse(Files.exists(ArchiveDay.file(directory, "binance", SECOND)));
    }

    /** Binance publishes a day pair by pair. */
    @Test
    void aDayThatIsStillBeingPublishedIsNotSaved() throws Exception {
        for (int i = 0; i < 20; i++) {
            put("A" + i + "USDT", FIRST, 0, -1);
            if (i < 18) {
                put("A" + i + "USDT", SECOND, 0, -1);
            }
        }
        // It does not make up for the two that are missing.
        put("NEWUSDT", SECOND, 0, -1);

        Exception failure = assertThrows(IOException.class, () -> download().run(FIRST, SECOND));

        assertTrue(failure.getMessage().contains(SECOND.toString()), failure.getMessage());
        assertTrue(log.stream().anyMatch(line -> line.contains("WARNING") && line.contains("18 of the 20")),
                () -> "" + log);
        assertTrue(Files.exists(ArchiveDay.file(directory, "binance", FIRST)));
        assertFalse(Files.exists(ArchiveDay.file(directory, "binance", SECOND)));

        put("A18USDT", SECOND, 0, -1);
        download().run(FIRST, SECOND);

        assertTrue(Files.exists(ArchiveDay.file(directory, "binance", SECOND)));
    }

    @Test
    void aDayBeforeTheOneThatIsThereIsComparedToo() throws Exception {
        put("AUSDT", FIRST, 0, -1);
        put("AUSDT", SECOND, 0, -1);
        put("BUSDT", SECOND, 0, -1);
        download().run(SECOND, SECOND);

        assertThrows(IOException.class, () -> download().run(FIRST, SECOND));

        assertFalse(Files.exists(ArchiveDay.file(directory, "binance", FIRST)));
    }

    @Test
    void tellsWhichSymbolsWereLeftOut() throws Exception {
        put("AUSDT", FIRST, 0, -1);
        put("AXYZ", FIRST, 0, -1);

        download().run(FIRST, FIRST);

        assertTrue(log.getFirst().contains("[AXYZ]"), () -> "" + log);
        try (ArchiveDay day = ArchiveDay.open(directory, "binance", FIRST)) {
            assertEquals(1, day.pairs().size());
        }
    }

    @Test
    void theLongestKnownEndingIsTheQuote() {
        assertQuote("BTC", "USDT", "BTCUSDT");
        assertQuote("XRP", "RLUSD", "XRPRLUSD");
        assertQuote("U", "USD", "UUSD");
        assertQuote("BTC", "U", "BTCU");
        assertQuote("BTC", "EURI", "BTCEURI");
        assertQuote("币安人生", "USDT", "币安人生USDT");
        assertTrue(BinanceArchive.instrument("BTCXYZ").isEmpty());
    }

    private static void assertQuote(String base, String quote, String symbol) {
        assertEquals(new Instrument("binance", symbol, base, quote),
                BinanceArchive.instrument(symbol).orElseThrow());
    }

    // Bybit

    @Test
    void tradesOfBybitBecomeSecondsWithBuyersAndSellers() throws Exception {
        putBybit("ADAMNT", FIRST, "id,timestamp,price,volume,side,rpi\n"
                + trade(1, 5, 0, 2.0, 1, "buy") + trade(2, 5, 999, 4.0, 2, "sell") + trade(3, 5, 999, 1.0, 3, "buy")
                + trade(4, 8, 1, 3.0, 1, "sell"));
        // An older file, or it would be new.
        files.put("/spot/ADAMNT/ADAMNT-2024-01.csv.gz", new byte[0]);

        bybitDownload().run(FIRST, FIRST);

        try (ArchiveDay day = ArchiveDay.open(directory, "bybit", FIRST)) {
            Instrument pair = new Instrument("bybit", "ADAMNT", "ADA", "MNT");
            assertEquals(List.of(new ArchiveDay.Pair(pair, 0, ArchiveDay.SECONDS - 1)), day.pairs());
            for (int second = 0; second < ArchiveDay.SECONDS; second++) {
                assertEquals(switch (second) {
                    case 5 -> Map.of(pair, new Bar(2, 4, 1, 1, 5, 8, 3));
                    case 8 -> Map.of(pair, new Bar(3, 3, 3, 3, 0, 3, 1));
                    default -> Map.of();
                }, day.next());
            }
        }
        assertFalse(Files.exists(ArchiveDay.file(directory, "binance", FIRST)));
    }

    /** Without trades there is no file, but the pair can be traded all the same. */
    @Test
    void aBybitPairIsThereFromItsFirstTradeEver() throws Exception {
        LocalDate third = SECOND.plusDays(1);
        for (LocalDate date : List.of(FIRST, SECOND, third)) {
            putBybit("BTCUSDT", date, 0, -1);
        }
        putBybit("QUIETUSDT", FIRST, LISTING, -1);
        putBybit("QUIETUSDT", third, 0, -1);
        putBybit("NEWUSDT", SECOND, LISTING, -1);
        putBybit("NEWUSDT", third, LISTING, -1);
        putBybit("GONEUSDT", FIRST.minusDays(9), 0, -1);

        bybitDownload(0).run(FIRST, third);

        int last = ArchiveDay.SECONDS - 1;
        // BTC and QUIET have no older files here.
        assertEquals(Map.of("BTCUSDT", 0, "QUIETUSDT", LISTING), firstSeconds(FIRST));
        assertEquals(Map.of("BTCUSDT", 0, "QUIETUSDT", 0, "NEWUSDT", LISTING), firstSeconds(SECOND));
        assertEquals(Map.of("BTCUSDT", 0, "QUIETUSDT", 0, "NEWUSDT", 0), firstSeconds(third));
        try (ArchiveDay day = ArchiveDay.open(directory, "bybit", SECOND)) {
            assertTrue(day.pairs().stream().allMatch(pair -> pair.lastSecond() == last), () -> "" + day.pairs());
        }
        // Nothing is asked for that the lists do not have.
        assertFalse(requests.containsKey(bybitPath("QUIETUSDT", SECOND)), () -> "" + requests);
    }

    /** For the same month there may be both a file of the month and files of its days. */
    @Test
    void aBybitFileOfAMonthCountsOnlyWithoutFilesOfItsDays() throws Exception {
        LocalDate first = LocalDate.of(2026, 12, 1);
        LocalDate fifth = first.plusDays(4);
        for (LocalDate date : List.of(first, fifth)) {
            putBybit("BTCUSDT", date, 0, -1);
            putBybit("OLDUSDT", date.plusDays(1), 0, -1);
        }
        putBybit("NEWUSDT", fifth, LISTING, -1);
        for (String month : List.of("NEWUSDT-2026-12", "OLDUSDT-2026-12", "OLDUSDT-2026-11")) {
            files.put("/spot/" + month.substring(0, 7) + "/" + month + ".csv.gz", new byte[0]);
        }

        bybitDownload(0).run(first, first);
        bybitDownload(0).run(fifth, fifth);

        assertEquals(Map.of("BTCUSDT", 0, "OLDUSDT", 0), firstSeconds(first));
        assertEquals(Map.of("BTCUSDT", 0, "OLDUSDT", 0, "NEWUSDT", LISTING), firstSeconds(fifth));
    }

    private Map<String, Integer> firstSeconds(LocalDate date) throws IOException {
        Map<String, Integer> seconds = new TreeMap<>();
        try (ArchiveDay day = ArchiveDay.open(directory, "bybit", date)) {
            day.pairs().forEach(pair -> seconds.put(pair.instrument().symbol(), pair.firstSecond()));
        }
        return seconds;
    }

    @Test
    void aTruncatedBybitFileIsFetchedAgain() throws Exception {
        putBybit("AUSDT", FIRST, 0, -1);
        truncated.put(bybitPath("AUSDT", FIRST), 2);

        bybitDownload().run(FIRST, FIRST);

        assertEquals(3, requests.get(bybitPath("AUSDT", FIRST)));
    }

    @Test
    void aBybitFileThatIsNotAsExpectedFails() {
        String header = "id,timestamp,price,volume,side,rpi\n";
        for (String csv : List.of(header, "id,timestamp,price,size,side,rpi\n" + trade(1, 5, 0, 1, 1, "buy"),
                header + trade(1, 5, 0, 1, 1, "bought"), header + trade(1, 5, 0, -1, 1, "buy"),
                header + trade(1, -1, 0, 1, 1, "buy"), header + trade(1, ArchiveDay.SECONDS, 0, 1, 1, "buy"),
                header + trade(1, 5, 0, 1, 1, "buy") + trade(2, 4, 0, 1, 1, "buy"), header + "1,2\n")) {
            putBybit("AUSDT", FIRST, csv);

            assertThrows(IOException.class, () -> bybitDownload().run(FIRST, FIRST), csv);

            assertArrayEquals(new String[0], directory.toFile().list());
        }
    }

    @Test
    void theQuotesOfBybit() {
        for (String[] pair : new String[][] {{"BTC", "XUSD"}, {"USDT", "AED"}, {"USDT", "USD"}, {"USDC", "USD1"},
                {"BBSOL", "SOL"}, {"METH", "ETH"}, {"BTC", "USDE"}, {"BTC", "RLUSD"}, {"XUSD", "USDT"}}) {
            String symbol = pair[0] + pair[1];
            assertEquals(new Instrument("bybit", symbol, pair[0], pair[1]),
                    BybitArchive.instrument(symbol).orElseThrow());
        }
        assertTrue(BybitArchive.instrument("SPOTTEST1SPOTTEST2").isEmpty());
    }

    // Both exchanges

    @Test
    void aPumpOnBothIsOneEventOnceTheyAreJoined() throws Exception {
        archive();
        bybitArchive();
        download().run(FIRST, SECOND);
        bybitDownload().run(FIRST, SECOND);

        ReplayReport report = replay(BOTH, List.of(), SECOND);

        List<Map<String, String>> events = events(report);
        assertEquals(1, events.size(), () -> "" + events);
        assertEquals("币安COIN", events.getFirst().get("coin"));
        assertEquals("binance bybit", events.getFirst().get("exchanges"));
        String text = text(report);
        assertTrue(text.contains("joined by their prices: 3\n"), text);
        assertTrue(text.contains("    2026-12-26 00:11  BTC "), text);
        assertTrue(text.contains("not joined: 0\n"), text);
        assertEquals(text, text(replay(BOTH, List.of(), SECOND)));
    }

    /** As in normal running, when the joins of the days before are stored. */
    @Test
    void joinsOfAnotherRunHoldFromTheStart() throws Exception {
        archive();
        bybitArchive();
        for (LocalDate date : List.of(FIRST, SECOND)) {
            // Before prices can join it.
            put("EARLYUSDT", date, 0, date.equals(SECOND) ? 300 : -1);
            putBybit("EARLYUSDT", date, 0, date.equals(SECOND) ? 300 : -1);
        }
        download().run(FIRST, SECOND);
        bybitDownload().run(FIRST, SECOND);
        Path file = directory.resolve("joins.csv");
        ReplayReport first = replay(BOTH, List.of(), SECOND);
        first.writeJoins(file);
        assertEquals(3, events(first).size());

        ReplayReport second = replay(BOTH, Joins.read(file, "binance", "bybit"), SECOND);

        assertEquals(2, events(second).size());
        String text = text(second);
        assertTrue(text.contains("joined by their prices: 0\n"), text);
        assertTrue(text.contains("joined before the start: 4\n"), text);
    }

    // The archive

    private void bybitArchive() {
        for (LocalDate date : List.of(FIRST, SECOND)) {
            putBybit("BTCUSDT", date, 0, -1);
            putBybit("币安COINUSDT", date, 0, date.equals(SECOND) ? PUMP : -1);
            putBybit("QUIETUSDT", date, 0, -1);
        }
    }

    /** As {@link #put(String, LocalDate, int, int)}. */
    private void putBybit(String symbol, LocalDate date, int from, int pump) {
        var random = new Random(symbol.hashCode() - date.toEpochDay());
        var csv = new StringBuilder("id,timestamp,price,volume,side,rpi\n");
        int id = 0;
        for (int second = from; second < ArchiveDay.SECONDS; second++) {
            boolean busy = pump >= 0 && second >= pump && second < pump + 60;
            if (second % 5 == 0 || busy) {
                double risen = pump < 0 ? 0 : Math.clamp((second - pump) / 59.0, 0, 1);
                double price = 100 * (1 + 0.1 * risen + 0.0002 * random.nextGaussian());
                double volume = busy ? 20_000 : 3_000 * (0.5 + random.nextDouble());
                csv.append(trade(date, ++id, second, 100, price, volume * 0.6 / price, "buy"))
                        .append(trade(date, ++id, second, 200, price, volume * 0.4 / price, "sell"));
            }
        }
        putBybit(symbol, date, csv.toString());
    }

    /** On the first day. */
    private static String trade(int id, int second, int millis, double price, double quantity, String side) {
        return trade(FIRST, id, second, millis, price, quantity, side);
    }

    private static String trade(LocalDate date, int id, int second, int millis, double price, double quantity,
                                String side) {
        return id + "," + ((secondsUntil(date) + second) * 1_000 + millis) + "," + price + "," + quantity + ","
                + side + ",0\n";
    }

    private void putBybit(String symbol, LocalDate date, String csv) {
        try {
            var gzip = new ByteArrayOutputStream();
            try (var out = new GZIPOutputStream(gzip)) {
                out.write(csv.getBytes(StandardCharsets.US_ASCII));
            }
            files.put(bybitPath(symbol, date), gzip.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String bybitPath(String symbol, LocalDate date) {
        return "/spot/" + symbol + "/" + symbol + "_" + date + ".csv.gz";
    }

    /** BTC, a coin that pumps on the second day, and one that does nothing. */
    private void archive() {
        for (LocalDate date : List.of(FIRST, SECOND)) {
            put("BTCUSDT", date, 0, -1);
            put("币安COINUSDT", date, 0, date.equals(SECOND) ? PUMP : -1);
            put("QUIETUSDT", date, 0, -1);
        }
    }

    /**
     * Trades every fifth second of the day from this one on.
     *
     * @param pump when it begins to rise by 10% within a minute; -1 for never
     */
    private void put(String symbol, LocalDate date, int from, int pump) {
        var random = new Random(symbol.hashCode() + date.toEpochDay());
        var csv = new StringBuilder();
        for (int second = from; second < ArchiveDay.SECONDS; second++) {
            boolean busy = pump >= 0 && second >= pump && second < pump + 60;
            if (second % 5 == 0 || busy) {
                double risen = pump < 0 ? 0 : Math.clamp((second - pump) / 59.0, 0, 1);
                double price = 100 * (1 + 0.1 * risen + 0.0002 * random.nextGaussian());
                double volume = busy ? 20_000 : 3_000 * (0.5 + random.nextDouble());
                csv.append(line(date, second, price, volume));
            }
        }
        put(symbol, date, csv.toString());
    }

    private static String line(LocalDate date, int second, double price, double volume) {
        long micros = (secondsUntil(date) + second) * 1_000_000;
        return String.format(Locale.ROOT,
                "%1$d,%2$.4f,%2$.4f,%2$.4f,%2$.4f,%3$.4f,%4$d,%5$.4f,8,%6$.4f,%7$.4f,0%n",
                micros, price, volume / price, micros + 999_999, volume, volume * 0.6 / price, volume * 0.6);
    }

    private void put(String symbol, LocalDate date, String csv) {
        try {
            var zip = new ByteArrayOutputStream();
            try (var out = new ZipOutputStream(zip)) {
                out.putNextEntry(new ZipEntry(symbol + "-1s-" + date + ".csv"));
                out.write(csv.getBytes(StandardCharsets.US_ASCII));
            }
            files.put(path(symbol, date), zip.toByteArray());
            String checksum = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(zip.toByteArray()));
            files.put(path(symbol, date) + ".CHECKSUM",
                    (checksum + "  " + symbol + ".zip\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String path(String symbol, LocalDate date) {
        return "/data/spot/daily/klines/" + symbol + "/1s/" + symbol + "-1s-" + date + ".zip";
    }

    private static long secondsUntil(LocalDate date) {
        return date.toEpochDay() * ArchiveDay.SECONDS;
    }

    // What is tested

    private ArchiveDownload download() {
        return download(ArchiveDownload.MIN_SHARE);
    }

    private ArchiveDownload download(double minShare) {
        return new ArchiveDownload(new BinanceArchive(archiveUri("/"), Duration.ofMillis(1)), directory, minShare,
                log::add);
    }

    private ArchiveDownload bybitDownload() {
        return bybitDownload(ArchiveDownload.MIN_SHARE);
    }

    private ArchiveDownload bybitDownload(double minShare) {
        return new ArchiveDownload(new BybitArchive(archiveUri("/spot/"), Duration.ofMillis(1)), directory, minShare,
                log::add);
    }

    private URI archiveUri(String path) {
        return URI.create("http://localhost:" + server.getAddress().getPort() + path);
    }

    private ReplayReport replay() throws IOException {
        return replay(SECOND);
    }

    private ReplayReport replay(LocalDate to) throws IOException {
        return replay(BINANCE, List.of(), to);
    }

    private ReplayReport replay(List<String> exchanges, List<CoinLink> links, LocalDate to) throws IOException {
        var report = new ReplayReport(exchanges);
        new ArchiveReplay(exchanges, ReplayOptions.parse(new String[0], Set.of()).settings(), report, links)
                .run(directory, FIRST, to);
        return report;
    }

    private static String text(ReplayReport report) {
        return report.text(SECOND.atStartOfDay(ZoneOffset.UTC).toInstant(),
                SECOND.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant());
    }

    private List<Map<String, String>> events(ReplayReport report) throws IOException {
        Path file = directory.resolve("events.csv");
        report.write(file);
        List<String> lines = Files.readAllLines(file);
        String[] names = lines.getFirst().split(",");
        List<Map<String, String>> events = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] values = line.split(",", -1);
            Map<String, String> event = new TreeMap<>();
            for (int i = 0; i < names.length; i++) {
                event.put(names[i], values[i]);
            }
            events.add(event);
        }
        return events;
    }
}

package com.itwillf.scanner.archive;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.Pair;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import com.itwillf.scanner.replay.ReplayOptions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Fetches the one-second candles of every Binance spot pair from Binance's public archive into an
 * {@link ArchiveDay} for each day. A day that is there is not fetched again.
 *
 * <p>The archive counts single trades and the live feed aggregated ones. So its numbers of trades
 * are somewhat higher, and a replay passes the least number of trades a little more often.
 *
 * <p>{@code ./gradlew :scanner:archiveDownload --args='--to=2026-12-27 --days=15 --dir=/tmp/archive'}
 */
public final class ArchiveDownload {

    private static final URI ARCHIVE =
            URI.create("https://s3-ap-northeast-1.amazonaws.com/data.binance.vision/");
    private static final String KLINES = "data/spot/daily/klines/";
    /** What pairs are traded against. The names of symbols do not say where the base ends. */
    private static final Set<String> QUOTES = Set.of("USDT", "USDC", "FDUSD", "TUSD", "USD1", "U", "USD",
            "USDS", "RLUSD", "BTC", "ETH", "BNB", "SOL", "XRP", "DOGE", "TRX", "TRY", "EUR", "EURI", "BRL",
            "JPY", "MXN", "PLN", "ARS", "ZAR", "UAH", "RON", "CZK", "IDR", "COP", "THB", "AED", "KZT");
    private static final int PARALLEL = 24;
    private static final int ATTEMPTS = 5;
    /**
     * A day must have this share of the pairs of a day next to it. The archive gets the files of a day
     * one after the other, and one that is not there yet looks like a pair that did not trade.
     */
    static final double MIN_SHARE = 0.95;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final long DAY_MICROS = 86_400_000_000L;

    private final URI archive;
    private final Path directory;
    private final Duration retryDelay;
    private final double minShare;
    private final Consumer<String> log;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT).build();

    /**
     * @param archive    ends with a slash
     * @param minShare   see {@link #MIN_SHARE}
     * @param retryDelay before the second attempt; it doubles with each further one
     */
    ArchiveDownload(URI archive, Path directory, Duration retryDelay, double minShare,
                    Consumer<String> log) {
        this.archive = archive;
        this.directory = directory;
        this.retryDelay = retryDelay;
        this.minShare = minShare;
        this.log = log;
    }

    public static void main(String[] args) throws Exception {
        ReplayOptions options = ReplayOptions.parse(args, Set.of("to", "days", "dir"));
        LocalDate to = LocalDate.parse(options.required("to"));
        int days = Integer.parseInt(options.required("days"));
        new ArchiveDownload(ARCHIVE, Path.of(options.required("dir")), Duration.ofSeconds(1),
                MIN_SHARE, System.out::println).run(to.minusDays(days - 1), to);
    }

    /** Both days included. */
    void run(LocalDate from, LocalDate to) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        List<LocalDate> missing = from.datesUntil(to.plusDays(1))
                .filter(date -> !Files.exists(ArchiveDay.file(directory, date))).toList();
        if (missing.isEmpty()) {
            log.accept("Every day is there already");
            return;
        }
        List<Instrument> pairs = new ArrayList<>();
        List<String> leftOut = new ArrayList<>();
        for (String symbol : symbols()) {
            instrument(symbol).ifPresentOrElse(pairs::add, () -> leftOut.add(symbol));
        }
        log.accept(pairs.size() + " symbols, and " + leftOut.size() + " left out without a known quote: "
                + leftOut);
        List<LocalDate> incomplete = new ArrayList<>();
        for (LocalDate date : missing) {
            if (!fetch(date, pairs)) {
                incomplete.add(date);
            }
        }
        if (!incomplete.isEmpty()) {
            throw new IOException("Not saved, because the archive lacks too many pairs: " + incomplete
                    + ". Try again later");
        }
    }

    /** The longest known ending is the quote. Empty if there is none, or nothing before it. */
    static Optional<Instrument> instrument(String symbol) {
        // From the longest one that leaves a base.
        for (int split = 1; split < symbol.length(); split++) {
            if (QUOTES.contains(symbol.substring(split))) {
                return Optional.of(new Instrument(ArchiveDay.EXCHANGE, symbol,
                        symbol.substring(0, split), symbol.substring(split)));
            }
        }
        return Optional.empty();
    }

    /** Returns false, and saves nothing, if the day does not look complete. */
    private boolean fetch(LocalDate date, List<Instrument> pairs) throws IOException, InterruptedException {
        long startedAt = System.nanoTime();
        List<PairDay> days = new ArrayList<>();
        long seconds = 0;
        ExecutorService workers = Executors.newFixedThreadPool(PARALLEL);
        try {
            List<Future<Optional<PairDay>>> results = pairs.stream()
                    .map(pair -> workers.submit(() -> fetch(date, pair))).toList();
            for (Future<Optional<PairDay>> result : results) {
                Optional<PairDay> day = result.get();
                if (day.isPresent()) {
                    days.add(day.get());
                    seconds += day.get().size();
                }
            }
        } catch (ExecutionException e) {
            throw new IOException("Cannot fetch " + date + ": " + e.getCause().getMessage(), e.getCause());
        } finally {
            workers.shutdownNow();
        }
        if (days.isEmpty()) {
            throw new IOException("The archive has nothing of " + date + " yet");
        }
        if (!isComplete(date, days)) {
            return false;
        }
        ArchiveDay.write(directory, date, days);
        log.accept("%s: %d pairs, %d seconds with trades, %d MB, in %d s".formatted(date, days.size(),
                seconds, Files.size(ArchiveDay.file(directory, date)) / 1_000_000,
                (System.nanoTime() - startedAt) / 1_000_000_000));
        return true;
    }

    /** Compared with the days before and after it, if they are there. */
    private boolean isComplete(LocalDate date, List<PairDay> days) throws IOException {
        Set<Instrument> found = days.stream().map(day -> day.pair().instrument()).collect(Collectors.toSet());
        for (LocalDate neighbour : List.of(date.minusDays(1), date.plusDays(1))) {
            if (!Files.exists(ArchiveDay.file(directory, neighbour))) {
                continue;
            }
            try (ArchiveDay day = ArchiveDay.open(directory, neighbour)) {
                long shared = day.pairs().stream().filter(pair -> found.contains(pair.instrument())).count();
                if (shared < minShare * day.pairs().size()) {
                    log.accept("WARNING: %s is NOT saved. The archive has only %d of the %d pairs of %s, so it is "
                            .formatted(date, shared, day.pairs().size(), neighbour)
                            + "probably still being published");
                    return false;
                }
            }
        }
        return true;
    }

    /** Empty if the archive has no file of this pair and day. */
    private Optional<PairDay> fetch(LocalDate date, Instrument pair) throws IOException, InterruptedException {
        String symbol = pair.symbol();
        URI file = archive.resolve(KLINES + encoded(symbol) + "/1s/" + encoded(symbol) + "-1s-" + date + ".zip");
        return persistently(() -> {
            Optional<byte[]> checksum = get(URI.create(file + ".CHECKSUM"));
            if (checksum.isEmpty()) {
                return Optional.empty();
            }
            byte[] zip = get(file).orElseThrow(() -> new IOException(file + " is missing"));
            String expected = new String(checksum.get(), StandardCharsets.UTF_8).strip().split("\\s+")[0];
            if (!sha256(zip).equalsIgnoreCase(expected)) {
                throw new IOException("wrong checksum of " + file);
            }
            return Optional.of(parse(pair, date, zip));
        });
    }

    // Requests

    private interface Request<T> {
        T run() throws IOException, InterruptedException;
    }

    private <T> T persistently(Request<T> request) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return request.run();
            } catch (IOException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
                Thread.sleep(retryDelay.multipliedBy(1L << attempt - 1));
            }
        }
    }

    /** Empty if there is no such file. */
    private Optional<byte[]> get(URI uri) throws IOException, InterruptedException {
        var response = http.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT).build(),
                BodyHandlers.ofByteArray());
        return switch (response.statusCode()) {
            case 200 -> Optional.of(response.body());
            case 404 -> Optional.empty();
            default -> throw new IOException("HTTP status " + response.statusCode() + " for " + uri);
        };
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every symbol that the archive has ever had. */
    private List<String> symbols() throws IOException, InterruptedException {
        List<String> symbols = new ArrayList<>();
        String marker = "";
        while (marker != null) {
            URI page = archive.resolve("?delimiter=/&prefix=" + KLINES + "&marker=" + encoded(marker));
            Element listing = persistently(() -> xml(
                    get(page).orElseThrow(() -> new IOException("no listing at " + page))));
            List<String> prefixes = texts(listing.getElementsByTagName("CommonPrefixes"));
            prefixes.forEach(prefix -> symbols.add(
                    prefix.strip().substring(KLINES.length()).replace("/", "")));
            boolean more = texts(listing.getElementsByTagName("IsTruncated")).contains("true");
            if (more && prefixes.isEmpty()) {
                throw new IOException("an empty page of the listing");
            }
            marker = more ? prefixes.getLast().strip() : null;
        }
        return symbols;
    }

    private static Element xml(byte[] body) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(body)).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("a listing that cannot be read", e);
        }
    }

    private static List<String> texts(NodeList nodes) {
        return Stream.iterate(0, i -> i < nodes.getLength(), i -> i + 1)
                .map(i -> nodes.item(i).getTextContent()).toList();
    }

    // Candles

    /**
     * Lines of: open time, open, high, low, close, volume, close time, quote volume, trades, volume
     * bought by takers, quote volume bought by takers. Times are in microseconds.
     */
    private static PairDay parse(Instrument pair, LocalDate date, byte[] zip) throws IOException {
        byte[] csv;
        try (var files = new ZipInputStream(new ByteArrayInputStream(zip))) {
            if (files.getNextEntry() == null) {
                throw new IOException("nothing in the file of " + pair.symbol());
            }
            csv = files.readAllBytes();
        }
        long dayMicros = date.toEpochDay() * DAY_MICROS;
        var day = new PairDay();
        int first = -1;
        int last = -1;
        int[] ends = new int[12];
        try {
            for (int from = 0; from < csv.length; from = ends[11] + 1) {
                findEnds(csv, from, ends);
                long micros = Long.parseLong(text(csv, from, ends[0])) - dayMicros;
                if (micros < 0 || micros >= DAY_MICROS || micros % 1_000_000 != 0) {
                    throw new IOException("not a second of " + date + " in the file of " + pair.symbol());
                }
                last = (int) (micros / 1_000_000);
                first = first < 0 ? last : first;
                int trades = Integer.parseInt(text(csv, ends[7] + 1, ends[8]));
                if (trades > 0) {
                    double bought = number(csv, ends, 10);
                    day.add(last, new Bar(number(csv, ends, 1), number(csv, ends, 2), number(csv, ends, 3),
                            number(csv, ends, 4), bought, Math.max(0, number(csv, ends, 7) - bought), trades));
                }
            }
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            throw new IOException("a line of " + pair.symbol() + " that cannot be read", e);
        }
        if (first < 0) {
            throw new IOException("no lines in the file of " + pair.symbol());
        }
        return day.of(new Pair(pair, first, last));
    }

    /** Of the first 11 fields, and of the line. */
    private static void findEnds(byte[] csv, int from, int[] ends) {
        int field = 0;
        int at = from;
        for (; at < csv.length && csv[at] != '\n'; at++) {
            if (csv[at] == ',') {
                ends[field++] = at;
            }
        }
        if (field != 11) {
            throw new IllegalArgumentException(field + " commas");
        }
        ends[11] = at;
    }

    private static double number(byte[] csv, int[] ends, int field) {
        return Double.parseDouble(text(csv, ends[field - 1] + 1, ends[field]));
    }

    private static String text(byte[] csv, int from, int end) {
        return new String(csv, from, end - from, StandardCharsets.ISO_8859_1);
    }
}

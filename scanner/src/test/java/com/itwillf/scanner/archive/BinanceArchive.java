package com.itwillf.scanner.archive;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.Pair;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Binance's one-second candles.
 *
 * <p>The archive counts single trades and the live feed aggregated ones. So its numbers of trades
 * are somewhat higher, and a replay passes the least number of trades a little more often.
 */
final class BinanceArchive implements ArchiveSource {

    static final URI ADDRESS =
            URI.create("https://s3-ap-northeast-1.amazonaws.com/data.binance.vision/");
    private static final String EXCHANGE = "binance";
    private static final String KLINES = "data/spot/daily/klines/";
    /** What pairs are traded against. The names of symbols do not say where the base ends. */
    private static final Set<String> QUOTES = Set.of("USDT", "USDC", "FDUSD", "TUSD", "USD1", "U", "USD",
            "USDS", "RLUSD", "BTC", "ETH", "BNB", "SOL", "XRP", "DOGE", "TRX", "TRY", "EUR", "EURI", "BRL",
            "JPY", "MXN", "PLN", "ARS", "ZAR", "UAH", "RON", "CZK", "IDR", "COP", "THB", "AED", "KZT");
    private static final long DAY_MICROS = 86_400_000_000L;

    private final URI archive;
    private final ArchiveFiles files;

    /**
     * @param archive    ends with a slash
     * @param retryDelay before the second attempt; it doubles with each further one
     */
    BinanceArchive(URI archive, Duration retryDelay) {
        this.archive = archive;
        files = new ArchiveFiles(retryDelay);
    }

    @Override
    public String exchange() {
        return EXCHANGE;
    }

    @Override
    public Optional<Instrument> pair(String symbol) {
        return instrument(symbol);
    }

    static Optional<Instrument> instrument(String symbol) {
        return ArchiveSource.split(EXCHANGE, symbol, QUOTES);
    }

    @Override
    public Optional<PairDay> fetch(LocalDate date, Instrument pair) throws IOException, InterruptedException {
        String path = ArchiveFiles.encoded(pair.symbol());
        URI file = archive.resolve(KLINES + path + "/1s/" + path + "-1s-" + date + ".zip");
        return files.persistently(() -> {
            Optional<byte[]> checksum = files.get(URI.create(file + ".CHECKSUM"));
            if (checksum.isEmpty()) {
                return Optional.empty();
            }
            byte[] zip = files.get(file).orElseThrow(() -> new IOException(file + " is missing"));
            String expected = new String(checksum.get(), StandardCharsets.UTF_8).strip().split("\\s+")[0];
            if (!sha256(zip).equalsIgnoreCase(expected)) {
                throw new IOException("wrong checksum of " + file);
            }
            return Optional.of(parse(pair, date, zip));
        });
    }

    @Override
    public List<String> symbols() throws IOException, InterruptedException {
        List<String> symbols = new ArrayList<>();
        String marker = "";
        while (marker != null) {
            URI page = archive.resolve("?delimiter=/&prefix=" + KLINES + "&marker=" + ArchiveFiles.encoded(marker));
            Element listing = files.persistently(() -> xml(
                    files.get(page).orElseThrow(() -> new IOException("no listing at " + page))));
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

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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

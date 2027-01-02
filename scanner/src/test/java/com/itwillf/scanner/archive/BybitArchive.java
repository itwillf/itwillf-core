package com.itwillf.scanner.archive;

import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.Pair;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Bybit's single trades. A day on which a pair did not trade has no file. So a pair counts as there
 * from its first trade ever to the end of the day of its last file, and as quiet where a file is
 * missing in between.
 */
final class BybitArchive implements ArchiveSource {

    static final URI ADDRESS = URI.create("https://public.bybit.com/spot/");
    private static final String EXCHANGE = "bybit";
    /** What pairs are traded against, or were. The names of symbols do not say where the base ends. */
    private static final Set<String> QUOTES = Set.of("USDT", "USDC", "USD1", "USDE", "USDG", "USD", "RLUSD",
            "XUSD", "DAI", "BTC", "ETH", "SOL", "MNT", "EUR", "PLN", "BRL", "BRZ", "AED", "TRY", "GBP");
    private static final Pattern LINK = Pattern.compile("<a href=\"([^\"/]+)/?\">");
    /** Such as BTCUSDT_2026-12-28.csv.gz, and for a whole month BTCUSDT-2024-01.csv.gz. */
    private static final Pattern FILE = Pattern.compile(".*(?:_(\\d{4}-\\d{2}-\\d{2})|-(\\d{4}-\\d{2}))\\.csv\\.gz");

    private final URI archive;
    private final ArchiveFiles files;
    /** The days with a file; for a month of which there is only one file, its first day. */
    private final Map<Instrument, NavigableSet<LocalDate>> days = new ConcurrentHashMap<>();

    /**
     * @param archive    ends with a slash
     * @param retryDelay before the second attempt; it doubles with each further one
     */
    BybitArchive(URI archive, Duration retryDelay) {
        this.archive = archive;
        files = new ArchiveFiles(retryDelay);
    }

    @Override
    public String exchange() {
        return EXCHANGE;
    }

    @Override
    public List<String> symbols() throws IOException, InterruptedException {
        return links(archive);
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
        String symbol = ArchiveFiles.encoded(pair.symbol());
        URI directory = archive.resolve(symbol + "/");
        NavigableSet<LocalDate> has = days.get(pair);
        if (has == null) {
            has = days(links(directory));
            days.put(pair, has);
        }
        if (has.isEmpty() || date.isBefore(has.first()) || date.isAfter(has.last())) {
            return Optional.empty();
        }
        PairDay day = new PairDay();
        if (has.contains(date)) {
            URI file = directory.resolve(symbol + "_" + date + ".csv.gz");
            day = files.persistently(() -> BybitDay.parse(pair, date,
                    files.get(file).orElseThrow(() -> new IOException(file + " is missing"))));
        }
        int first = date.equals(has.first()) ? day.firstSecond() : 0;
        return Optional.of(day.of(new Pair(pair, first, ArchiveDay.SECONDS - 1)));
    }

    /** The names on a page that lists a directory. */
    private List<String> links(URI page) throws IOException, InterruptedException {
        String html = new String(files.persistently(() ->
                files.get(page).orElseThrow(() -> new IOException("no listing at " + page))), StandardCharsets.UTF_8);
        List<String> names = LINK.matcher(html).results().map(link -> link.group(1)).toList();
        if (names.isEmpty()) {
            throw new IOException("nothing listed at " + page);
        }
        return names;
    }

    /** A month has a file of its own beside those of its days, which alone tell when the pair traded. */
    private static NavigableSet<LocalDate> days(List<String> names) throws IOException {
        NavigableSet<LocalDate> days = new TreeSet<>();
        Set<LocalDate> months = new HashSet<>();
        for (String name : names) {
            Optional<MatchResult> file = FILE.matcher(name).results().findFirst();
            if (file.isPresent()) {
                String day = file.get().group(1);
                try {
                    if (day != null) {
                        days.add(LocalDate.parse(day));
                    } else {
                        months.add(LocalDate.parse(file.get().group(2) + "-01"));
                    }
                } catch (DateTimeException e) {
                    throw new IOException("a file without a date: " + name, e);
                }
            }
        }
        months.removeIf(month -> !days.subSet(month, month.plusMonths(1)).isEmpty());
        days.addAll(months);
        return days;
    }
}

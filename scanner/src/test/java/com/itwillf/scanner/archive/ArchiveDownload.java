package com.itwillf.scanner.archive;

import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import com.itwillf.scanner.replay.ReplayOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Fetches the seconds of every spot pair from the exchanges' public archives into an {@link ArchiveDay}
 * for each exchange and day. A day that is there is not fetched again.
 *
 * <p>{@code ./gradlew :scanner:archiveDownload --args='--exchanges=binance,bybit --to=2026-12-27
 * --days=15 --dir=/tmp/archive'}
 */
public final class ArchiveDownload {

    private static final int PARALLEL = 24;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
    /**
     * A day must have this share of the pairs of a day next to it. The archive gets the files of a day
     * one after the other, and one that is not there yet looks like a pair that did not trade.
     */
    static final double MIN_SHARE = 0.95;

    private final ArchiveSource source;
    private final Path directory;
    private final double minShare;
    private final Consumer<String> log;

    /** @param minShare see {@link #MIN_SHARE} */
    ArchiveDownload(ArchiveSource source, Path directory, double minShare, Consumer<String> log) {
        this.source = source;
        this.directory = directory;
        this.minShare = minShare;
        this.log = log;
    }

    public static void main(String[] args) throws Exception {
        ReplayOptions options = ReplayOptions.parse(args, Set.of("exchanges", "to", "days", "dir"));
        LocalDate to = LocalDate.parse(options.required("to"));
        int days = Integer.parseInt(options.required("days"));
        IOException failure = null;
        for (String exchange : options.exchanges()) {
            try {
                new ArchiveDownload(source(exchange), Path.of(options.required("dir")), MIN_SHARE,
                        System.out::println).run(to.minusDays(days - 1), to);
            } catch (IOException e) {
                // One that is late with a day does not hold up the other.
                System.out.println(exchange + ": " + e.getMessage());
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static ArchiveSource source(String exchange) {
        return switch (exchange) {
            case "binance" -> new BinanceArchive(BinanceArchive.ADDRESS, RETRY_DELAY);
            case "bybit" -> new BybitArchive(BybitArchive.ADDRESS, RETRY_DELAY);
            default -> throw new IllegalArgumentException("no archive of " + exchange);
        };
    }

    /** Both days included. */
    void run(LocalDate from, LocalDate to) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        List<LocalDate> missing = from.datesUntil(to.plusDays(1))
                .filter(date -> !Files.exists(ArchiveDay.file(directory, source.exchange(), date))).toList();
        if (missing.isEmpty()) {
            log.accept(source.exchange() + ": every day is there already");
            return;
        }
        List<Instrument> pairs = new ArrayList<>();
        List<String> leftOut = new ArrayList<>();
        for (String symbol : source.symbols()) {
            source.pair(symbol).ifPresentOrElse(pairs::add, () -> leftOut.add(symbol));
        }
        log.accept(source.exchange() + ": " + pairs.size() + " symbols, and " + leftOut.size()
                + " left out without a known quote: " + leftOut);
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

    /** Returns false, and saves nothing, if the day does not look complete. */
    private boolean fetch(LocalDate date, List<Instrument> pairs) throws IOException, InterruptedException {
        long startedAt = System.nanoTime();
        List<PairDay> days = new ArrayList<>();
        long seconds = 0;
        ExecutorService workers = Executors.newFixedThreadPool(PARALLEL);
        try {
            List<Future<Optional<PairDay>>> results = pairs.stream()
                    .map(pair -> workers.submit(() -> source.fetch(date, pair))).toList();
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
        ArchiveDay.write(directory, source.exchange(), date, days);
        log.accept("%s %s: %d pairs, %d seconds with trades, %d MB, in %d s".formatted(source.exchange(), date,
                days.size(), seconds, Files.size(ArchiveDay.file(directory, source.exchange(), date)) / 1_000_000,
                (System.nanoTime() - startedAt) / 1_000_000_000));
        return true;
    }

    /** Compared with the days before and after it, if they are there. */
    private boolean isComplete(LocalDate date, List<PairDay> days) throws IOException {
        Set<Instrument> found = days.stream().map(day -> day.pair().instrument()).collect(Collectors.toSet());
        for (LocalDate neighbour : List.of(date.minusDays(1), date.plusDays(1))) {
            if (!Files.exists(ArchiveDay.file(directory, source.exchange(), neighbour))) {
                continue;
            }
            try (ArchiveDay day = ArchiveDay.open(directory, source.exchange(), neighbour)) {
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
}

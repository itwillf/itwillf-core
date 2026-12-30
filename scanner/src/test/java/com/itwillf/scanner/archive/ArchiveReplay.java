package com.itwillf.scanner.archive;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarRecorder;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.Pair;
import com.itwillf.scanner.replay.Replay;
import com.itwillf.scanner.replay.ReplayOptions;
import com.itwillf.scanner.replay.ReplayReport;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Runs the detection over days from Binance's archive ({@link ArchiveDownload}), second by second.
 * The first day only tells what is normal. Everything comes through one connection.
 *
 * <p>{@code ./gradlew :scanner:archiveReplay --args='--dir=/tmp/archive --from=2026-12-25
 * --to=2026-12-26 --out=/tmp/events.csv --itwillf.detection.page-bar=7'}
 */
public final class ArchiveReplay {

    private static final int CONNECTION = 0;
    private static final long SECOND_MS = 1_000;

    private final MarketWatch watch;
    /** Makes the minutes that the normals are worked out from, as in the scanner. */
    private final BarRecorder recorder;
    /** Every pair seen so far, with the time of its listing if that was in this period. */
    private final Map<Instrument, OptionalLong> seen = new HashMap<>();
    private final Set<Instrument> ready = new HashSet<>();

    ArchiveReplay(DetectionSettings settings, ReplayReport report) {
        watch = report.watch(ArchiveDay.EXCHANGE, settings);
        recorder = new BarRecorder(ArchiveDay.EXCHANGE, watch::history);
    }

    public static void main(String[] args) throws IOException {
        long startedAt = System.nanoTime();
        ReplayOptions options = ReplayOptions.parse(args, Set.of("dir", "from", "to", "out"));
        LocalDate from = LocalDate.parse(options.required("from"));
        LocalDate to = LocalDate.parse(options.required("to"));
        var report = new ReplayReport();
        new ArchiveReplay(options.settings(), report).run(Path.of(options.required("dir")), from, to);
        Replay.print(report, from.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
                to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), options.optional("out"));
        System.err.printf("Took %d s%n", (System.nanoTime() - startedAt) / 1_000_000_000);
    }

    /** Both days included. */
    void run(Path directory, LocalDate from, LocalDate to) throws IOException {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("The first day only tells what is normal, so there must be two");
        }
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            try (ArchiveDay day = ArchiveDay.open(directory, date)) {
                run(day, date.toEpochDay() * ArchiveDay.SECONDS, date.isAfter(from));
            }
        }
    }

    /** @param firstSecond since 1970 */
    private void run(ArchiveDay day, long firstSecond, boolean detects) throws IOException {
        // The seconds in which a pair comes or goes.
        Set<Integer> changes = new HashSet<>(Set.of(0));
        for (Pair pair : day.pairs()) {
            changes.add(pair.firstSecond());
            changes.add(pair.lastSecond() + 1);
            // Unless it was there from the very first second.
            boolean isNew = detects || pair.firstSecond() > 0;
            seen.putIfAbsent(pair.instrument(), isNew
                    ? OptionalLong.of((firstSecond + pair.firstSecond()) * SECOND_MS) : OptionalLong.empty());
        }
        Set<Instrument> pairs = Set.of();
        for (int second = 0; second < ArchiveDay.SECONDS; second++) {
            if (changes.contains(second)) {
                pairs = pairs(day, second);
                if (detects) {
                    prepare(pairs);
                }
            }
            Map<Instrument, Bar> traded = day.next();
            var closed = new ClosedSecond(ArchiveDay.EXCHANGE, CONNECTION, (firstSecond + second) * SECOND_MS,
                    pairs, traded, Set.of());
            recorder.closed(closed);
            if (detects) {
                watch.sink(ArchiveDay.EXCHANGE).closed(closed);
            }
        }
    }

    private static Set<Instrument> pairs(ArchiveDay day, int second) {
        Set<Instrument> pairs = new HashSet<>();
        for (Pair pair : day.pairs()) {
            if (pair.firstSecond() <= second && second <= pair.lastSecond()) {
                pairs.add(pair.instrument());
            }
        }
        return Set.copyOf(pairs);
    }

    private void prepare(Set<Instrument> pairs) {
        // As in the scanner, one that comes back is prepared again: the detection may have forgotten it.
        ready.retainAll(pairs);
        Map<Instrument, OptionalLong> added = new HashMap<>();
        for (Instrument pair : pairs) {
            if (ready.add(pair)) {
                added.put(pair, seen.get(pair));
            }
        }
        watch.ready(added);
    }
}

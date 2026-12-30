package com.itwillf.scanner.archive;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.detect.DetectionSettings;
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
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Runs the detection over days from the exchanges' archives ({@link ArchiveDownload}), second by
 * second, as if both were on time. The first day only tells what is normal, so what both exchanges have
 * is joined from the second day on, unless an earlier run's file of joins is given. Everything of an
 * exchange comes through one connection.
 *
 * <p>{@code ./gradlew :scanner:archiveReplay --args='--exchanges=binance,bybit --dir=/tmp/archive
 * --from=2026-12-25 --to=2026-12-26 --out=/tmp/events.csv --joins=/tmp/joins.csv
 * --itwillf.detection.page-bar=7'}
 */
public final class ArchiveReplay {

    private static final int CONNECTION = 0;
    private static final long SECOND_MS = 1_000;

    private final MarketWatch watch;
    private final ReplayReport report;
    private final List<Feed> feeds;

    /**
     * @param report of the same exchanges
     * @param links  what is joined from the start
     */
    ArchiveReplay(List<String> exchanges, DetectionSettings settings, ReplayReport report, List<CoinLink> links) {
        this.report = report;
        watch = report.watch(settings, links);
        feeds = exchanges.stream().map(Feed::new).toList();
    }

    public static void main(String[] args) throws IOException {
        long startedAt = System.nanoTime();
        ReplayOptions options = ReplayOptions.parse(args,
                Set.of("exchanges", "dir", "from", "to", "out", "joins", "links"));
        LocalDate from = LocalDate.parse(options.required("from"));
        LocalDate to = LocalDate.parse(options.required("to"));
        options.joins(); // It fails now or never.
        var report = new ReplayReport(options.exchanges());
        new ArchiveReplay(options.exchanges(), options.settings(), report, options.links())
                .run(Path.of(options.required("dir")), from, to);
        Replay.print(report, from.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
                to.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), options);
        System.err.printf("Took %d s%n", (System.nanoTime() - startedAt) / 1_000_000_000);
    }

    /** Both days included. */
    void run(Path directory, LocalDate from, LocalDate to) throws IOException {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("The first day only tells what is normal, so there must be two");
        }
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            try {
                for (Feed feed : feeds) {
                    feed.open(directory, date, date.isAfter(from));
                }
                for (int second = 0; second < ArchiveDay.SECONDS; second++) {
                    for (Feed feed : feeds) {
                        feed.prepare(second);
                    }
                    for (Feed feed : feeds) {
                        feed.close(second);
                    }
                    report.compared();
                }
            } finally {
                for (Feed feed : feeds) {
                    feed.closeDay();
                }
            }
        }
    }

    /** What one exchange has of its own. */
    private final class Feed {

        private final String exchange;
        /** Makes the minutes that the normals are worked out from, as in the scanner. */
        private final BarRecorder recorder;
        /** Every pair seen so far, with the time of its listing if that was in this period. */
        private final Map<Instrument, OptionalLong> seen = new HashMap<>();
        private final Set<Instrument> ready = new HashSet<>();

        // Of the present day.
        private ArchiveDay day;
        private long firstSecond; // since 1970
        private boolean detects;
        /** The seconds in which a pair comes or goes. */
        private final Set<Integer> changes = new HashSet<>();
        private Set<Instrument> pairs = Set.of();

        Feed(String exchange) {
            this.exchange = exchange;
            recorder = new BarRecorder(exchange, watch::history);
        }

        void open(Path directory, LocalDate date, boolean detects) throws IOException {
            day = ArchiveDay.open(directory, exchange, date);
            firstSecond = date.toEpochDay() * ArchiveDay.SECONDS;
            this.detects = detects;
            changes.clear();
            changes.add(0);
            for (Pair pair : day.pairs()) {
                changes.add(pair.firstSecond());
                changes.add(pair.lastSecond() + 1);
                // Unless it was there from the very first second.
                boolean isNew = detects || pair.firstSecond() > 0;
                seen.putIfAbsent(pair.instrument(), isNew
                        ? OptionalLong.of((firstSecond + pair.firstSecond()) * SECOND_MS) : OptionalLong.empty());
            }
        }

        void closeDay() throws IOException {
            if (day != null) {
                day.close();
                day = null;
            }
        }

        void prepare(int second) {
            if (changes.contains(second)) {
                pairs = pairs(second);
                if (detects) {
                    prepare();
                }
            }
        }

        private Set<Instrument> pairs(int second) {
            Set<Instrument> there = new HashSet<>();
            for (Pair pair : day.pairs()) {
                if (pair.firstSecond() <= second && second <= pair.lastSecond()) {
                    there.add(pair.instrument());
                }
            }
            return Set.copyOf(there);
        }

        private void prepare() {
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

        /** To be called once for each second of the day. */
        void close(int second) throws IOException {
            var closed = new ClosedSecond(exchange, CONNECTION, (firstSecond + second) * SECOND_MS, pairs,
                    day.next(), Set.of());
            recorder.closed(closed);
            if (detects) {
                watch.sink(exchange).closed(closed);
            }
        }
    }
}

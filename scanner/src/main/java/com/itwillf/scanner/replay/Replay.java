package com.itwillf.scanner.replay;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.detect.Failures;
import com.itwillf.scanner.detect.KnownMinutes;
import com.itwillf.scanner.detect.WarmUp;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Runs the detection over the stored price history and reports what it finds. It only reads, a few
 * minutes of history at a time.
 *
 * <p>A bar is played as its last second, and the seconds before it as quiet ones. So a move is found
 * up to a bar later than it was, windows shorter than a bar are left out, and nothing waits to be
 * confirmed. A bar that is unknown makes all of its seconds unknown. Exchanges are played in step,
 * second by second.
 */
public final class Replay {

    private static final int CONNECTION = 0;
    private static final long SECOND_MS = 1_000;
    private static final long MINUTE_MS = 60 * SECOND_MS;
    private static final long HOUR_MS = 60 * MINUTE_MS;
    private static final long DAY_MS = 24 * HOUR_MS;
    /** What the normals look at, in whole hours: a day and 15 minutes. */
    private static final long PAST_MS = DAY_MS + HOUR_MS;
    /** An hour of 10 s bars can take 70 MB. */
    private static final long PIECE_MS = 10 * MINUTE_MS;

    private final BarStore store;
    private final int barSeconds;
    private final MarketWatch watch;

    private final ReplayReport report;
    private final List<Feed> feeds;
    /** The start of the next second to play. 0 before the first one. */
    private long nextMs;

    /**
     * @param barSeconds 10 or 60
     * @param settings   those of the scanner
     * @param report     of the same exchanges
     * @param links      what is joined from the start
     */
    Replay(BarStore store, List<String> exchanges, int barSeconds, DetectionSettings settings,
           ReplayReport report, List<CoinLink> links) {
        if (barSeconds != 10 && barSeconds != 60) {
            throw new IllegalArgumentException("There are bars of 10 s and of 60 s, not of " + barSeconds);
        }
        this.store = store;
        this.barSeconds = barSeconds;
        this.report = report;
        watch = report.watch(settings.forBars(barSeconds), links);
        feeds = exchanges.stream().map(Feed::new).toList();
    }

    /** The {@code replay} command. Returns the exit code. */
    public static int run(String url, String[] args) {
        try {
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("No DATABASE_URL, so there is no history");
            }
            ReplayOptions options = ReplayOptions.parse(args, Set.of("exchanges", "days", "bars", "out", "joins",
                    "links"));
            int days = Integer.parseInt(options.required("days"));
            if (days < 1) {
                throw new IllegalArgumentException("--days must be at least 1");
            }
            String bars = options.optional("bars");
            DetectionSettings settings = options.settings();
            options.joins(); // It fails now or never.
            var report = new ReplayReport(options.exchanges());
            // Whole hours, as the bars of a minute are stored.
            long toMs = Math.floorDiv(System.currentTimeMillis(), HOUR_MS) * HOUR_MS;
            long fromMs = toMs - days * DAY_MS;
            try (var pool = Database.open(url, 1)) {
                new Replay(new BarStore(pool), options.exchanges(), bars == null ? 10 : Integer.parseInt(bars),
                        settings, report, options.links()).run(fromMs, toMs);
            }
            print(report, Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs), options);
            return 0;
        } catch (Exception e) {
            System.err.println("The replay failed: " + Failures.describe(e));
            return 1;
        }
    }

    /** The text to standard output, and the events and joins to files if they are named. */
    public static void print(ReplayReport report, Instant from, Instant to, ReplayOptions options)
            throws IOException {
        // Not System.out, which cannot print every name without a UTF-8 locale.
        var out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        out.print(report.text(from, to));
        out.flush();
        if (options.optional("out") != null) {
            report.write(Path.of(options.optional("out")));
        }
        if (options.joins() != null) {
            report.writeJoins(Path.of(options.joins()));
        }
    }

    /** Both are the start of an hour. {@code toMs} is excluded. */
    void run(long fromMs, long toMs) {
        long pastMs = fromMs - PAST_MS;
        feeds.forEach(feed -> feed.known = new KnownMinutes(pastMs));
        for (long hourMs = pastMs; hourMs < toMs; hourMs += HOUR_MS) {
            if (hourMs < fromMs) {
                readPast(60, hourMs, hourMs + HOUR_MS);
                for (long ms = hourMs; barSeconds == 10 && ms < hourMs + HOUR_MS; ms += PIECE_MS) {
                    readPast(10, ms, ms + PIECE_MS);
                }
            } else if (barSeconds == 60) {
                read(hourMs, hourMs + HOUR_MS).values().forEach(this::playHour);
            } else {
                for (long ms = hourMs; ms < hourMs + HOUR_MS; ms += PIECE_MS) {
                    read(ms, ms + PIECE_MS).values().forEach(this::playMinute);
                }
                // It may know what the short bars do not, such as candles from the exchange.
                readPast(60, hourMs, hourMs + HOUR_MS);
            }
        }
    }

    /** The blocks to play, by start and exchange. */
    private SortedMap<Long, Map<Feed, BarChunk>> read(long fromMs, long toMs) {
        SortedMap<Long, Map<Feed, BarChunk>> blocks = new TreeMap<>();
        for (Feed feed : feeds) {
            feed.read(barSeconds, fromMs, toMs).forEach(chunk ->
                    blocks.computeIfAbsent(chunk.startMs(), startMs -> new LinkedHashMap<>()).put(feed, chunk));
        }
        return blocks;
    }

    private void readPast(int seconds, long fromMs, long toMs) {
        feeds.forEach(feed -> feed.read(seconds, fromMs, toMs).forEach(feed::learn));
    }

    // Playing

    private void playMinute(Map<Feed, BarChunk> minute) {
        play(minute, 0, 6);
        minute.forEach(Feed::learn);
    }

    private void playHour(Map<Feed, BarChunk> hour) {
        for (int i = 0; i < 60; i++) {
            int index = i;
            play(hour, i, i + 1);
            hour.forEach((feed, chunk) -> feed.learn(onlyMinute(chunk, index)));
        }
    }

    /** A finished minute, without those after it. */
    private static BarChunk onlyMinute(BarChunk hour, int index) {
        Map<Instrument, Bar[]> bars = HashMap.newHashMap(hour.pairs().size());
        for (Instrument pair : hour.pairs()) {
            Bar[] minutes = new Bar[60];
            minutes[index] = hour.bar(pair, index);
            bars.put(pair, minutes);
        }
        return new BarChunk(hour.exchange(), 60, hour.startMs(), bars);
    }

    /** The bars of one minute. An exchange without a block has nothing that is known in it. */
    private void play(Map<Feed, BarChunk> chunks, int from, int to) {
        long minuteMs = chunks.values().iterator().next().startMs() + from * barSeconds * SECOND_MS;
        // What is missing before it. Time after the last block is not played.
        while (nextMs != 0 && nextMs < minuteMs) {
            close(Feed::closeUnknown);
        }
        nextMs = minuteMs;
        for (Feed feed : feeds) {
            if (chunks.containsKey(feed)) {
                feed.prepare(chunks.get(feed), from, to);
            }
        }
        for (int i = from; i < to; i++) {
            for (Feed feed : feeds) {
                feed.take(chunks.get(feed), i);
            }
            for (int second = 1; second < barSeconds; second++) {
                close(Feed::closeQuiet);
            }
            close(Feed::closeTraded);
        }
    }

    /** One second of every exchange that has begun. */
    private void close(Consumer<Feed> how) {
        feeds.stream().filter(feed -> feed.hasBegun).forEach(how);
        report.compared();
        nextMs += SECOND_MS;
    }

    /** The start of its first known bar among these; -1 if there is none. */
    private static long firstKnownMs(BarChunk chunk, Instrument pair, int from, int to) {
        for (int i = from; i < to; i++) {
            if (chunk.bar(pair, i) != null) {
                return chunk.startMs() + i * chunk.barSeconds() * SECOND_MS;
            }
        }
        return -1;
    }

    /** What one exchange has of its own. */
    private final class Feed {

        private final String exchange;
        private KnownMinutes known;
        /** The start of the first known minute of any pair. */
        private long knownFromMs = Long.MAX_VALUE;
        /** The pairs of which any bar was known so far. */
        private final Set<Instrument> seen = new HashSet<>();
        private final Set<Instrument> ready = new HashSet<>();
        /** The pairs of the last minute that was played, as one object until they change. */
        private Set<Instrument> pairs = Set.of();
        private boolean hasBegun;
        /** Of the present bar. */
        private Map<Instrument, Bar> traded = Map.of();
        private Set<Instrument> unknown = Set.of();

        Feed(String exchange) {
            this.exchange = exchange;
        }

        List<BarChunk> read(int seconds, long fromMs, long toMs) {
            return store.read(exchange, seconds, Instant.ofEpochMilli(fromMs), Instant.ofEpochMilli(toMs));
        }

        void learn(BarChunk chunk) {
            watch.history(chunk);
            known.add(chunk);
            int bars = chunk.barSeconds() == 60 ? 60 : 6;
            for (Instrument pair : chunk.pairs()) {
                if (!seen.contains(pair) || knownFromMs > chunk.startMs()) {
                    long firstMs = firstKnownMs(chunk, pair, 0, bars);
                    if (firstMs >= 0) {
                        seen.add(pair);
                        knownFromMs = Math.min(knownFromMs, firstMs);
                    }
                }
            }
        }

        /**
         * As in the scanner, a pair is evaluated once its past day is known, or from its listing on. A
         * pair that appears when others have been known for a day is a new listing.
         */
        void prepare(BarChunk chunk, int from, int to) {
            hasBegun = true;
            if (!pairs.equals(chunk.pairs())) {
                pairs = chunk.pairs();
            }
            // As in the scanner, one that comes back is prepared again: the detection may have forgotten it.
            ready.retainAll(pairs);
            Map<Instrument, OptionalLong> added = new HashMap<>();
            for (Instrument pair : pairs) {
                if (ready.contains(pair)) {
                    continue;
                }
                if (known.unknownInPastDay(pair, nextMs) <= WarmUp.MAX_UNKNOWN_MINUTES) {
                    added.put(pair, OptionalLong.empty());
                } else if (!seen.contains(pair) && knownFromMs <= nextMs - DAY_MS) {
                    long firstMs = firstKnownMs(chunk, pair, from, to);
                    if (firstMs >= 0) {
                        added.put(pair, OptionalLong.of(firstMs));
                    }
                }
            }
            if (!added.isEmpty()) {
                ready.addAll(added.keySet());
                watch.ready(added);
            }
        }

        /** The bar to close next. Without a block, every pair is unknown. */
        void take(BarChunk chunk, int index) {
            traded = new HashMap<>();
            Set<Instrument> missing = new HashSet<>();
            for (Instrument pair : pairs) {
                Bar bar = chunk == null ? null : chunk.bar(pair, index);
                if (bar == null) {
                    missing.add(pair);
                } else if (bar.trades() > 0) {
                    traded.put(pair, bar);
                }
            }
            unknown = Set.copyOf(missing);
        }

        void closeTraded() {
            close(traded, unknown);
        }

        void closeQuiet() {
            close(Map.of(), unknown);
        }

        void closeUnknown() {
            close(Map.of(), pairs);
        }

        private void close(Map<Instrument, Bar> traded, Set<Instrument> unknown) {
            watch.sink(exchange).closed(new ClosedSecond(exchange, CONNECTION, nextMs, pairs, traded, unknown));
        }
    }
}

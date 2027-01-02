package com.itwillf.core.detect;

import static com.itwillf.core.detect.Trading.pair;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.core.detect.CoinTable.Tracker;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.BarRecorder;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Whatever can happen to a feed, at random: three connections that run behind, stop and swap pairs,
 * unknown and late-corrected seconds, pairs that are dropped, listed again and new, and coins whose
 * past day falls below the minimum.
 *
 * <p>The detector works out as little as it can. {@code detections.txt} has what it found when it
 * still worked out everything every time (commit ddd8fb4), so what has become faster must still find
 * the same. It was recorded again when a price that hardly moved stopped lending a volume the moves
 * of others: as many detections in every minute, some of them weaker. After a deliberate change of
 * what counts as unusual, copy {@code build/detections.txt} there; after any other change, a
 * difference is a mistake.
 */
class DetectorFuzzTest {

    private static final int SECONDS = 1_500;
    private static final int CONNECTIONS = 3;
    private static final long MINUTE_MS = 60_000;
    private static final CoinTable COINS = new CoinTable(Set.of("USDT", "USDC"), Set.of("EUR"),
            Set.of("S1B", "S2B", "S3B", "S4B", "S5B"), Map.of("WBTC", new Tracker("BTC", 1),
                    "S1X", new Tracker("S1B", 3), "C3L", new Tracker("C3", 2)), Map.of());

    /** What was found in one minute. */
    private static final class Minute {
        int count;
        double strength;
        double multiple;
        double change;
        double startPrice;

        void add(Detection detection) {
            count++;
            strength += detection.strength();
            multiple += Double.isNaN(detection.multiple()) ? 1 : detection.multiple();
            change += Math.abs(detection.change());
            startPrice += Math.log(detection.startPrice());
        }
    }

    @Test
    void findsWhatItFoundWhenItWorkedOutEverything() throws IOException {
        List<String> actual = new ArrayList<>();
        for (int seed = 1; seed <= 3; seed++) {
            for (Map.Entry<Long, Minute> entry : new Feed(seed).run().entrySet()) {
                Minute minute = entry.getValue();
                actual.add(String.format(Locale.ROOT, "%d %d %d %.5f %.5f %.7f %.5f", seed, entry.getKey(),
                        minute.count, minute.strength, minute.multiple, minute.change, minute.startPrice));
            }
        }
        Files.write(Path.of("build", "detections.txt"), actual);

        List<String> expected;
        try (var in = DetectorFuzzTest.class.getResourceAsStream("detections.txt")) {
            expected = new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        }
        for (int line = 0; line < Math.min(expected.size(), actual.size()); line++) {
            assertSame(expected.get(line), actual.get(line));
        }
        assertEquals(expected.size(), actual.size());
    }

    /** Prices were kept as floats once, so the last digits may differ. */
    private static void assertSame(String expected, String actual) {
        String[] one = expected.split(" ");
        String[] other = actual.split(" ");
        String message = "seed, minute, count, sums: expected " + expected + " but was " + actual;
        for (int i = 0; i < one.length; i++) {
            double number = Double.parseDouble(one[i]);
            assertEquals(number, Double.parseDouble(other[i]), i < 3 ? 0 : 1e-3 + 1e-4 * Math.abs(number),
                    message);
        }
    }

    /** The same input for two detectors. The second one gets it without what the first makes use of. */
    private static final class Feed {
        final Random random;
        final Trading trading;
        final Detector detector = new Detector(TestSettings.DEFAULT, COINS, null);
        final Detector plain = new Detector(TestSettings.DEFAULT, COINS, null);
        final BarRecorder recorder = new BarRecorder(Trading.EXCHANGE, this::history);
        final List<Instrument> pairs = new ArrayList<>();
        final Map<Instrument, Integer> connections = new HashMap<>();
        final Set<Instrument> dropped = new HashSet<>();
        final Map<Instrument, Integer> unknown = new HashMap<>();
        final List<Deque<ClosedSecond>> waiting = new ArrayList<>();
        final List<Set<Instrument>> lastSets = new ArrayList<>();
        final int[] lag = {0, 1, 2};
        final int[] outage = new int[CONNECTIONS];
        /** By the second in which they are told. */
        final Map<Integer, List<Runnable>> corrections = new HashMap<>();
        final Map<Long, Minute> found = new TreeMap<>();
        int listed;

        Feed(int seed) {
            random = new Random(seed);
            trading = new Trading(seed);
            add("BTC", "USDT", 50_000, 60_000);
            add("ETH", "USDT", 3_000, 30_000);
            for (int i = 1; i <= 12; i++) {
                add("C" + i, "USDT", i, i % 4 == 0 ? 2.5 : 600);
            }
            for (int i = 1; i <= 5; i++) {
                add("S" + i + "B", "USDT", 10 * i, i == 5 ? 2.5 : 500);
            }
            add("WBTC", "USDT", 50_000, 300);
            add("S1X", "USDT", 5, 300);
            add("C3L", "USDT", 2, 200);
            add("C1", "BTC", 1 / 50_000.0, 600 / 50_000.0);
            add("USDT", "TRY", 40, 40 * 900);
            add("C2", "TRY", 80, 40 * 500);
            add("C1", "USDC", 1, 40);
            add("EUR", "USDT", 1.1, 800);
            for (int i = 0; i < CONNECTIONS; i++) {
                waiting.add(new ArrayDeque<>());
                lastSets.add(Set.of());
            }
        }

        void add(String base, String quote, double price, double volume) {
            Instrument pair = pair(base, quote);
            trading.add(pair, price, volume);
            pairs.add(pair);
            connections.put(pair, random.nextInt(CONNECTIONS));
        }

        void history(BarChunk chunk) {
            detector.history(chunk);
            // One pair at a time.
            for (Instrument pair : chunk.pairs()) {
                Bar[] bars = new Bar[chunk.barSeconds() == 60 ? 60 : 6];
                for (int i = 0; i < bars.length; i++) {
                    bars[i] = chunk.bar(pair, i);
                }
                plain.history(new BarChunk(chunk.exchange(), chunk.barSeconds(), chunk.startMs(),
                        Map.of(pair, bars)));
            }
        }

        void ready(Instrument pair, OptionalLong listedAtMs) {
            detector.ready(Map.of(pair, listedAtMs));
            plain.ready(Map.of(pair, listedAtMs));
        }

        Map<Long, Minute> run() {
            // C7 has a normal for no window of 5 minutes yet, and nobody knows the past of C6.
            Instrument young = pair("C7", "USDT");
            Instrument strange = pair("C6", "USDT");
            for (BarChunk chunk : trading.history(trading.pairs(), 24 * 60 + 15)) {
                Map<Instrument, Bar[]> bars = new HashMap<>();
                for (Instrument pair : chunk.pairs()) {
                    long ageMs = Trading.START - chunk.startMs();
                    if (ageMs <= (pair.equals(strange) ? 0 : pair.equals(young) ? 180 : 9_999) * MINUTE_MS) {
                        Bar[] of = new Bar[6];
                        for (int i = 0; i < 6; i++) {
                            of[i] = chunk.bar(pair, i);
                        }
                        bars.put(pair, of);
                    }
                }
                history(new BarChunk(Trading.EXCHANGE, 10, chunk.startMs(), bars));
            }
            // They trade $216,000 a day, and what lifts them over the minimum leaves the past day soon.
            leaveSoon("C4", 7);
            leaveSoon("C8", 11);
            leaveSoon("C12", 16);
            leaveSoon("S5B", 9);
            pairs.forEach(pair -> ready(pair, OptionalLong.empty()));
            for (int second = 0; second < SECONDS; second++) {
                if (second > 310) {
                    somethingHappens(second);
                }
                List<Trade> trades = trading.next();
                for (int connection = 0; connection < CONNECTIONS; connection++) {
                    close(connection, second, trades);
                }
                corrections.getOrDefault(second, List.of()).forEach(Runnable::run);
                for (int connection = 0; connection < CONNECTIONS; connection++) {
                    while (waiting.get(connection).size() > lag[connection]) {
                        deliver(waiting.get(connection).removeFirst());
                    }
                }
            }
            return found;
        }

        void leaveSoon(String coin, int minutes) {
            Bar large = new Bar(5, 5, 5, 5, 10_000, 10_000, 10);
            history(new BarChunk(Trading.EXCHANGE, 10, Trading.START + (minutes - 24 * 60) * MINUTE_MS,
                    Map.of(pair(coin, "USDT"), new Bar[] {large, large, large, large, large, large})));
        }

        void somethingHappens(int second) {
            if (random.nextInt(12) == 0) {
                Instrument pair = any();
                int seconds = 1 + random.nextInt(60);
                trading.move(pair, (random.nextBoolean() ? 1 : -1) * (0.01 + 0.1 * random.nextDouble()), seconds);
                if (random.nextInt(3) > 0) {
                    trading.volume(pair, 5 + random.nextInt(60), seconds + random.nextInt(40));
                }
            }
            if (random.nextInt(25) == 0) {
                trading.volume(any(), 5 + random.nextInt(300), 5 + random.nextInt(60));
            }
            if (random.nextInt(30) == 0) {
                trading.print(any(), (random.nextDouble() - 0.5) * 0.1);
            }
            if (random.nextInt(20) == 0) {
                trading.silent(any(), 1 + random.nextInt(700));
            }
            if (random.nextInt(60) == 0) {
                unknown.put(any(), second + 1 + random.nextInt(20));
            }
            if (random.nextInt(300) == 0) {
                outage[random.nextInt(CONNECTIONS)] = second + 1 + random.nextInt(60);
            }
            if (random.nextInt(100) == 0) {
                lag[random.nextInt(CONNECTIONS)] = random.nextInt(random.nextInt(4) == 0 ? 20 : 3);
            }
            if (random.nextInt(100) == 0) {
                connections.put(any(), random.nextInt(CONNECTIONS));
            }
            if (random.nextInt(60) == 0) {
                Instrument pair = any();
                if (dropped.remove(pair)) {
                    ready(pair, OptionalLong.empty());
                } else {
                    dropped.add(pair);
                }
            }
            if (random.nextInt(200) == 0) {
                add("N" + ++listed, "USDT", 1 + random.nextInt(9), 300 + random.nextInt(5_000));
                ready(pairs.getLast(), OptionalLong.of(trading.nowMs()));
            }
        }

        Instrument any() {
            return pairs.get(random.nextInt(pairs.size()));
        }

        void close(int connection, int second, List<Trade> trades) {
            Set<Instrument> covered = new HashSet<>();
            Set<Instrument> missing = new HashSet<>();
            for (Instrument pair : pairs) {
                if (connections.get(pair) == connection && !dropped.contains(pair)) {
                    covered.add(pair);
                    if (unknown.getOrDefault(pair, 0) > second) {
                        missing.add(pair);
                    }
                }
            }
            // The same object as long as nothing changes, as from the feed.
            if (!covered.equals(lastSets.get(connection))) {
                lastSets.set(connection, covered);
            }
            covered = lastSets.get(connection);
            if (outage[connection] > second || covered.isEmpty()) {
                return;
            }
            long startMs = trading.nowMs() - 1_000;
            waiting.get(connection).add(Trading.closed(connection, startMs, covered, trades, missing));
            if (random.nextInt(60) == 0) {
                Instrument pair = covered.stream().min(Comparator.comparing(Instrument::symbol)).orElseThrow();
                int later = second + 1 + random.nextInt(random.nextInt(6) == 0 ? 400 : 12);
                corrections.computeIfAbsent(later, s -> new ArrayList<>()).add(() -> {
                    recorder.unknown(pair, startMs);
                    detector.unknown(pair, startMs);
                    plain.unknown(pair, startMs);
                });
            }
        }

        void deliver(ClosedSecond second) {
            recorder.closed(second);
            List<Detection> detections = detector.closed(second);

            // Another set each time, and a bar for every pair, also if it did not trade.
            Map<Instrument, Bar> bars = new TreeMap<>(Comparator.comparing(Instrument::symbol).reversed());
            second.pairs().stream().filter(pair -> !second.unknown().contains(pair))
                    .forEach(pair -> bars.put(pair, second.traded().getOrDefault(pair, Bar.NONE)));
            assertEquals(detections, plain.closed(new ClosedSecond(second.exchange(), second.connection(),
                    second.startMs(), new HashSet<>(second.pairs()), bars, second.unknown())));

            Minute minute = found.computeIfAbsent((second.startMs() - Trading.START) / MINUTE_MS,
                    m -> new Minute());
            detections.forEach(minute::add);
        }
    }
}

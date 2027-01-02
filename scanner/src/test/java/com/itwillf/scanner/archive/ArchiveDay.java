package com.itwillf.scanner.archive;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * One UTC day of every pair of an exchange in one compressed file: only the seconds that traded, ordered by time so
 * that a replay reads them as they come. A file is complete, or it does not exist.
 */
final class ArchiveDay implements Closeable {

    static final int SECONDS = 24 * 60 * 60;
    /** Its files are named by the day alone, as before there was a second exchange. */
    private static final String FIRST_EXCHANGE = "binance";

    private static final int FORMAT = 1;
    private static final int BUFFER = 1 << 16;
    /** The pair's number, 6 prices and volumes, and the trades. */
    private static final int ROW_BYTES = Short.BYTES + 6 * Double.BYTES + Integer.BYTES;

    /**
     * A pair and the seconds of the day in which it was there, from the first to the last, both
     * included. What is not in the file between them did not trade.
     */
    record Pair(Instrument instrument, int firstSecond, int lastSecond) {
    }

    /** A pair and its seconds that traded, in order. */
    static final class PairDay {
        private Pair pair;
        private int size;
        private int[] seconds = new int[1_024];
        private Bar[] bars = new Bar[1_024];

        void add(int second, Bar bar) {
            if (size > 0 && second <= seconds[size - 1]) {
                throw new IllegalArgumentException("second " + second + " after " + seconds[size - 1]);
            }
            if (size == seconds.length) {
                seconds = Arrays.copyOf(seconds, size * 2);
                bars = Arrays.copyOf(bars, size * 2);
            }
            seconds[size] = second;
            bars[size++] = bar;
        }

        PairDay of(Pair whose) {
            pair = whose;
            return this;
        }

        Pair pair() {
            return pair;
        }

        int size() {
            return size;
        }

        /** The first that traded; there must be one. */
        int firstSecond() {
            return seconds[0];
        }
    }

    private final DataInputStream in;
    private final List<Pair> pairs;
    private final byte[] rows;

    private ArchiveDay(DataInputStream in, List<Pair> pairs) {
        this.in = in;
        this.pairs = pairs;
        rows = new byte[pairs.size() * ROW_BYTES];
    }

    static Path file(Path directory, String exchange, LocalDate date) {
        return directory.resolve((exchange.equals(FIRST_EXCHANGE) ? "" : exchange + "-") + date + ".seconds");
    }

    // Writing

    static void write(Path directory, String exchange, LocalDate date, List<PairDay> days)
            throws IOException {
        if (days.size() > Short.MAX_VALUE) {
            throw new IllegalArgumentException(days.size() + " pairs");
        }
        Path file = file(directory, exchange, date);
        Path unfinished = Files.createTempFile(directory, date + "-", ".unfinished");
        try {
            var deflater = new Deflater(Deflater.BEST_SPEED);
            try (var out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(
                    Files.newOutputStream(unfinished), deflater, BUFFER), BUFFER))) {
                write(out, date, days);
            } finally {
                deflater.end();
            }
            Files.move(unfinished, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(unfinished);
        }
    }

    private static void write(DataOutputStream out, LocalDate date, List<PairDay> days) throws IOException {
        out.writeInt(FORMAT);
        out.writeLong(date.toEpochDay());
        out.writeInt(days.size());
        for (PairDay day : days) {
            out.writeUTF(day.pair.instrument().symbol());
            out.writeUTF(day.pair.instrument().base());
            out.writeUTF(day.pair.instrument().quote());
            out.writeInt(day.pair.firstSecond());
            out.writeInt(day.pair.lastSecond());
        }
        int[] next = new int[days.size()];
        int[] traded = new int[days.size()];
        for (int second = 0; second < SECONDS; second++) {
            int count = 0;
            for (int i = 0; i < next.length; i++) {
                PairDay day = days.get(i);
                if (next[i] < day.size && day.seconds[next[i]] == second) {
                    traded[count++] = i;
                }
            }
            out.writeInt(count);
            for (int i = 0; i < count; i++) {
                int pair = traded[i];
                write(out, pair, days.get(pair).bars[next[pair]++]);
            }
        }
    }

    private static void write(DataOutputStream out, int pair, Bar bar) throws IOException {
        out.writeShort(pair);
        out.writeDouble(bar.open());
        out.writeDouble(bar.high());
        out.writeDouble(bar.low());
        out.writeDouble(bar.close());
        out.writeDouble(bar.buyVolume());
        out.writeDouble(bar.sellVolume());
        out.writeInt(bar.trades());
    }

    // Reading

    static ArchiveDay open(Path directory, String exchange, LocalDate date) throws IOException {
        Path file = file(directory, exchange, date);
        var in = new DataInputStream(new InflaterInputStream(
                Files.newInputStream(file), new Inflater(), BUFFER));
        try {
            if (in.readInt() != FORMAT || in.readLong() != date.toEpochDay()) {
                throw new IOException(file + " is not a file of this day and format");
            }
            int count = in.readInt();
            List<Pair> pairs = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                pairs.add(new Pair(new Instrument(exchange, in.readUTF(), in.readUTF(), in.readUTF()),
                        in.readInt(), in.readInt()));
            }
            return new ArchiveDay(in, List.copyOf(pairs));
        } catch (IOException | RuntimeException e) {
            in.close();
            throw e;
        }
    }

    List<Pair> pairs() {
        return pairs;
    }

    /** What traded in the next second. To be called once for each second of the day. */
    Map<Instrument, Bar> next() throws IOException {
        int count = in.readInt();
        in.readFully(rows, 0, count * ROW_BYTES);
        var row = ByteBuffer.wrap(rows);
        Map<Instrument, Bar> traded = HashMap.newHashMap(count);
        for (int i = 0; i < count; i++) {
            Instrument pair = pairs.get(row.getShort()).instrument();
            traded.put(pair, new Bar(row.getDouble(), row.getDouble(), row.getDouble(), row.getDouble(),
                    row.getDouble(), row.getDouble(), row.getInt()));
        }
        return traded;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}

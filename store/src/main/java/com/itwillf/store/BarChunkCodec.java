package com.itwillf.store;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;

/**
 * The compressed form of a {@link BarChunk}. Equal blocks give equal bytes.
 *
 * <p>A version byte, then a zlib stream of the number of pairs, the pairs, and the bars column by
 * column: the state of every bar, then of the traded bars every open, every high and so on. In each
 * column all bars of the first pair come first. Prices and volumes are floats, about 7 digits.
 * Counts are variable-length integers, 7 bits to a byte, lowest first.
 */
final class BarChunkCodec {

    /** Far above any real block: an hour of 10,000 pairs takes about 17 MB. */
    static final int MAX_INFLATED = 64 << 20;

    private static final byte VERSION = 1;

    private static final byte UNKNOWN = 0;
    private static final byte NO_TRADES = 1;
    private static final byte TRADED = 2;

    /** Two one-character texts with their lengths, and whether a symbol follows. */
    private static final int MIN_PAIR_BYTES = 5;

    private static final Comparator<Instrument> PAIR_ORDER = Comparator.comparing(Instrument::base)
            .thenComparing(Instrument::quote)
            .thenComparing(Instrument::symbol);

    /** In the order of the constructor of {@link Bar}. */
    private static final List<ToDoubleFunction<Bar>> FLOAT_COLUMNS = List.of(
            Bar::open, Bar::high, Bar::low, Bar::close, Bar::buyVolume, Bar::sellVolume);

    private BarChunkCodec() {
    }

    static byte[] encode(BarChunk chunk) {
        var raw = new ByteArrayOutputStream();
        try {
            write(chunk, new DataOutputStream(raw));
        } catch (IOException e) {
            throw new UncheckedIOException(e); // cannot happen in memory
        }
        if (raw.size() > MAX_INFLATED) {
            throw new IllegalArgumentException(chunk + " is too large: " + raw.size() + " bytes");
        }
        return deflate(raw);
    }

    /** Throws {@link IllegalArgumentException} if the body is damaged or of another version. */
    static BarChunk decode(String exchange, int barSeconds, long startMs, byte[] body) {
        try {
            ByteBuffer raw = ByteBuffer.wrap(inflate(body));
            BarChunk chunk = read(exchange, barSeconds, startMs, raw);
            if (raw.hasRemaining()) {
                throw new IllegalArgumentException(raw.remaining() + " bytes too many");
            }
            return chunk;
        } catch (IllegalArgumentException | BufferUnderflowException | DataFormatException e) {
            throw new IllegalArgumentException("cannot read the block of " + exchange + ", " + barSeconds
                    + " s, " + startMs + ": " + e, e);
        }
    }

    private static void write(BarChunk chunk, DataOutputStream out) throws IOException {
        List<Instrument> pairs = chunk.pairs().stream().sorted(PAIR_ORDER).toList();
        writeCount(out, pairs.size());
        for (Instrument pair : pairs) {
            if (!pair.exchange().equals(chunk.exchange())) {
                throw new IllegalArgumentException(pair + " in " + chunk);
            }
            writeText(out, pair.base());
            writeText(out, pair.quote());
            boolean ownSymbol = !pair.symbol().equals(pair.base() + pair.quote());
            out.writeBoolean(ownSymbol);
            if (ownSymbol) {
                writeText(out, pair.symbol());
            }
        }

        var traded = new ArrayList<Bar>();
        int count = barCount(chunk.barSeconds());
        for (Instrument pair : pairs) {
            for (int i = 0; i < count; i++) {
                Bar bar = chunk.bar(pair, i);
                if (bar == null) {
                    out.writeByte(UNKNOWN);
                } else if (bar.trades() == 0) {
                    out.writeByte(NO_TRADES);
                } else {
                    out.writeByte(TRADED);
                    traded.add(bar);
                }
            }
        }
        for (ToDoubleFunction<Bar> column : FLOAT_COLUMNS) {
            for (Bar bar : traded) {
                out.writeFloat((float) column.applyAsDouble(bar));
            }
        }
        for (Bar bar : traded) {
            writeCount(out, bar.trades());
        }
    }

    /** Every size read is checked against the bytes that are left before memory is taken for it. */
    private static BarChunk read(String exchange, int barSeconds, long startMs, ByteBuffer raw) {
        int count = barCount(barSeconds);
        int pairCount = readCount(raw);
        if (pairCount > raw.remaining() / (MIN_PAIR_BYTES + count)) {
            throw new IllegalArgumentException(pairCount + " pairs in " + raw.remaining() + " bytes");
        }
        var pairs = new ArrayList<Instrument>(pairCount);
        for (int i = 0; i < pairCount; i++) {
            String base = readText(raw);
            String quote = readText(raw);
            String symbol = raw.get() == 0 ? base + quote : readText(raw);
            pairs.add(new Instrument(exchange, symbol, base, quote));
        }

        byte[] states = new byte[pairCount * count];
        raw.get(states);
        int traded = 0;
        for (byte state : states) {
            if (state < UNKNOWN || state > TRADED) {
                throw new IllegalArgumentException("bar state " + state);
            }
            if (state == TRADED) {
                traded++;
            }
        }
        if (traded > raw.remaining() / (FLOAT_COLUMNS.size() * Float.BYTES + 1)) {
            throw new IllegalArgumentException(traded + " traded bars in " + raw.remaining() + " bytes");
        }
        float[][] columns = new float[FLOAT_COLUMNS.size()][traded];
        for (float[] column : columns) {
            raw.asFloatBuffer().get(column);
            raw.position(raw.position() + traded * Float.BYTES);
        }

        Map<Instrument, Bar[]> bars = HashMap.newHashMap(pairCount);
        int next = 0;
        for (int i = 0; i < pairCount; i++) {
            var of = new Bar[count];
            for (int j = 0; j < count; j++) {
                byte state = states[i * count + j];
                if (state == NO_TRADES) {
                    of[j] = Bar.NONE;
                } else if (state == TRADED) {
                    of[j] = new Bar(columns[0][next], columns[1][next], columns[2][next], columns[3][next],
                            columns[4][next], columns[5][next], readCount(raw));
                    next++;
                }
            }
            bars.put(pairs.get(i), of);
        }
        return new BarChunk(exchange, barSeconds, startMs, bars);
    }

    private static int barCount(int barSeconds) {
        return barSeconds == 10 ? 6 : 60;
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writeCount(out, bytes.length);
        out.write(bytes);
    }

    private static String readText(ByteBuffer raw) {
        int length = readCount(raw);
        if (length > raw.remaining()) {
            throw new BufferUnderflowException();
        }
        byte[] bytes = new byte[length];
        raw.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeCount(DataOutputStream out, int count) throws IOException {
        int rest = count;
        while (rest > 0x7f) {
            out.writeByte(rest & 0x7f | 0x80);
            rest >>>= 7;
        }
        out.writeByte(rest);
    }

    private static int readCount(ByteBuffer raw) {
        long count = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            byte next = raw.get();
            count |= (next & 0x7fL) << shift;
            if (next >= 0 && count <= Integer.MAX_VALUE) {
                return (int) count;
            }
        }
        throw new IllegalArgumentException("a number that is too large");
    }

    private static byte[] deflate(ByteArrayOutputStream raw) {
        var body = new ByteArrayOutputStream();
        body.write(VERSION);
        var deflater = new Deflater();
        try (var out = new DeflaterOutputStream(body, deflater)) {
            raw.writeTo(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // cannot happen in memory
        } finally {
            deflater.end();
        }
        return body.toByteArray();
    }

    /** The whole stream, which zlib checks against its checksum. */
    private static byte[] inflate(byte[] body) throws DataFormatException {
        if (body.length == 0 || body[0] != VERSION) {
            throw new IllegalArgumentException(body.length == 0 ? "empty" : "format version " + body[0]);
        }
        var raw = new ByteArrayOutputStream();
        var buffer = new byte[8192];
        var inflater = new Inflater();
        try {
            inflater.setInput(body, 1, body.length - 1);
            while (!inflater.finished()) {
                int length = inflater.inflate(buffer);
                if (length == 0 && !inflater.finished()) {
                    throw new DataFormatException("the stream is cut off");
                }
                if (raw.size() + length > MAX_INFLATED) {
                    throw new DataFormatException("more than " + MAX_INFLATED + " bytes");
                }
                raw.write(buffer, 0, length);
            }
            if (inflater.getRemaining() > 0) {
                throw new DataFormatException(inflater.getRemaining() + " bytes after the stream");
            }
        } finally {
            inflater.end();
        }
        return raw.toByteArray();
    }
}

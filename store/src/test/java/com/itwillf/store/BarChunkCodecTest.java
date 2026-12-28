package com.itwillf.store;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.Instrument;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BarChunkCodecTest {

    private static final long START = Instant.parse("2026-12-25T10:00:00Z").toEpochMilli();
    private static final Instrument BTC = new Instrument("binance", "BTCUSDT", "BTC", "USDT");
    private static final Instrument CHINESE = new Instrument("binance", "币安人生USDT", "币安人生", "USDT");
    private static final Instrument DASHED = new Instrument("binance", "ETH-USD", "ETH", "USD");
    // Each number is exact as a float.
    private static final Bar TRADED = new Bar(1.5, 2.5, 0.5, 2.0, 1024.0, 0.25, 300);
    private static final Bar ONE_SIDED = new Bar(8.0, 8.0, 8.0, 8.0, 0.0, 16.0, 1);

    @Test
    void roundTrips() {
        var chunk = minute(Map.of(
                BTC, new Bar[] {TRADED, null, Bar.NONE, ONE_SIDED, null, TRADED},
                CHINESE, new Bar[] {Bar.NONE, Bar.NONE, null, TRADED, Bar.NONE, Bar.NONE},
                DASHED, new Bar[6]));

        var decoded = decode(BarChunkCodec.encode(chunk));

        assertEquals("binance", decoded.exchange());
        assertEquals(10, decoded.barSeconds());
        assertEquals(START, decoded.startMs());
        assertSameBars(chunk, decoded, 6);
    }

    @Test
    void roundTripsAnHour() {
        var bars = new Bar[60];
        for (int i = 0; i < bars.length; i++) {
            bars[i] = i % 3 == 0 ? null : new Bar(i, i + 1, i, i, i, 0, i * 1_000_000);
        }
        var chunk = new BarChunk("binance", 60, START, Map.of(BTC, bars));

        assertSameBars(chunk, BarChunkCodec.decode("binance", 60, START, BarChunkCodec.encode(chunk)), 60);
    }

    @Test
    void roundTripsABlockWithoutPairs() {
        assertEquals(0, decode(BarChunkCodec.encode(minute(Map.of()))).pairs().size());
    }

    @Test
    void keepsSixDigitsOfSmallAndLargePrices() {
        for (double price : new double[] {0.00000123, 97123.45}) {
            var bar = new Bar(price, price, price, price, price, price, 1);

            var decoded = decode(BarChunkCodec.encode(minute(Map.of(BTC, new Bar[] {
                    bar, null, null, null, null, null})))).bar(BTC, 0);

            for (double value : new double[] {decoded.open(), decoded.high(), decoded.low(), decoded.close(),
                    decoded.buyVolume(), decoded.sellVolume()}) {
                assertEquals(price, value, price * 1e-6);
            }
        }
    }

    @Test
    void equalBlocksGiveEqualBytes() {
        var pairs = new ArrayList<Instrument>();
        for (int i = 0; i < 500; i++) {
            pairs.add(new Instrument("binance", "C" + i + "USDT", "C" + i, "USDT"));
        }
        // The same base and quote under two symbols.
        pairs.add(new Instrument("binance", "C1-USDT", "C1", "USDT"));

        assertArrayEquals(BarChunkCodec.encode(sameBars(pairs)), BarChunkCodec.encode(sameBars(pairs.reversed())));
    }

    @Test
    void rejectsAPairOfAnotherExchange() {
        var foreign = new Instrument("bybit", "BTCUSDT", "BTC", "USDT");

        assertThrows(IllegalArgumentException.class,
                () -> BarChunkCodec.encode(minute(Map.of(foreign, new Bar[6]))));
    }

    @Test
    void rejectsAnUnknownFormatVersion() {
        byte[] body = sample();
        body[0]++;

        assertThrows(IllegalArgumentException.class, () -> decode(body));
    }

    @Test
    void rejectsADamagedBody() {
        byte[] body = sample();

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (int i = 0; i < body.length; i++) {
                byte[] flipped = body.clone();
                flipped[i] ^= 0x55;
                assertThrows(IllegalArgumentException.class, () -> decode(flipped), "changed byte " + i);

                byte[] cut = Arrays.copyOf(body, i);
                assertThrows(IllegalArgumentException.class, () -> decode(cut), "cut to " + i);
            }
            assertThrows(IllegalArgumentException.class, () -> decode(Arrays.copyOf(body, body.length + 1)));
        });
    }

    // The checksum is right in these, so only the content gives them away.
    @Test
    void rejectsImpossibleContent() throws IOException {
        byte[] hugeCount = {-1, -1, -1, -1, 7};
        byte[] endlessNumber = new byte[100];
        Arrays.fill(endlessNumber, (byte) -1);
        byte[] hugeText = {1, -1, -1, -1, -1, 7, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
        byte[] hugeInflated = new byte[BarChunkCodec.MAX_INFLATED + 1];

        for (byte[] raw : List.of(hugeCount, endlessNumber, hugeText, hugeInflated, new byte[] {0, 0})) {
            byte[] body = compress(raw);
            assertThrows(IllegalArgumentException.class, () -> decode(body));
        }
    }

    private static byte[] compress(byte[] raw) throws IOException {
        var body = new ByteArrayOutputStream();
        body.write(sample()[0]);
        try (var deflated = new DeflaterOutputStream(body)) {
            deflated.write(raw);
        }
        return body.toByteArray();
    }

    private static byte[] sample() {
        return BarChunkCodec.encode(minute(Map.of(
                BTC, new Bar[] {TRADED, null, Bar.NONE, ONE_SIDED, null, TRADED},
                DASHED, new Bar[] {ONE_SIDED, TRADED, TRADED, null, null, null})));
    }

    private static BarChunk sameBars(List<Instrument> pairs) {
        var bars = new LinkedHashMap<Instrument, Bar[]>();
        for (Instrument pair : pairs) {
            bars.put(pair, new Bar[] {new Bar(1, 1, 1, 1, pair.symbol().hashCode(), 0, 1),
                    null, null, null, null, null});
        }
        return minute(bars);
    }

    private static BarChunk minute(Map<Instrument, Bar[]> bars) {
        return new BarChunk("binance", 10, START, bars);
    }

    private static BarChunk decode(byte[] body) {
        return BarChunkCodec.decode("binance", 10, START, body);
    }

    private static void assertSameBars(BarChunk expected, BarChunk actual, int count) {
        assertFalse(expected.pairs().isEmpty());
        assertEquals(expected.pairs(), actual.pairs());
        for (Instrument pair : expected.pairs()) {
            for (int i = 0; i < count; i++) {
                if (expected.bar(pair, i) == null) {
                    assertNull(actual.bar(pair, i));
                } else {
                    assertEquals(expected.bar(pair, i), actual.bar(pair, i));
                }
            }
        }
    }
}

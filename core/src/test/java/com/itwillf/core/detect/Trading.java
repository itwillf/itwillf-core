package com.itwillf.core.detect;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.BarChunk;
import com.itwillf.core.market.ClosedSecond;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Generates the trades of many pairs second by second, always the same ones for the same seed.
 * Prices are random walks, and what is told to happen is added to them.
 */
public final class Trading {

    public static final String EXCHANGE = "binance";
    /** The start of an hour. */
    public static final long START = 1_800_000_000_000L;
    /** The usual size of a change in 10 s. */
    public static final double NOISE = 0.0005;
    private static final int TRADES = 3;

    private final Random random;
    private final Map<Instrument, Stream> streams = new LinkedHashMap<>();
    private long nowMs = START;
    private long lastId;

    public Trading(long seed) {
        random = new Random(seed);
    }

    public static Instrument pair(String base, String quote) {
        return pair(EXCHANGE, base, quote);
    }

    public static Instrument pair(String exchange, String base, String quote) {
        return new Instrument(exchange, base + quote, base, quote);
    }

    /** @param volume in the quote currency, in a usual second */
    public Trading add(Instrument pair, double price, double volume) {
        return add(pair, price, volume, NOISE);
    }

    public Trading add(Instrument pair, double price, double volume, double noise) {
        streams.put(pair, new Stream(pair, price, volume, noise / Math.sqrt(10)));
        return this;
    }

    public void remove(Instrument pair) {
        streams.remove(pair);
    }

    /** In the order in which they were added. That of Set.copyOf is another one in every run. */
    public Set<Instrument> pairs() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(streams.keySet()));
    }

    /** The start of the next second. */
    public long nowMs() {
        return nowMs;
    }

    /** Without the noise of its last trade. */
    public double price(Instrument pair) {
        return streams.get(pair).price;
    }

    /** The price goes this far beyond its noise, evenly over the next seconds. */
    public void move(Instrument pair, double change, int seconds) {
        Stream stream = streams.get(pair);
        stream.step = Math.log1p(change) / seconds;
        stream.moveSeconds = seconds;
    }

    public void volume(Instrument pair, double multiple, int seconds) {
        Stream stream = streams.get(pair);
        stream.multiple = multiple;
        stream.busySeconds = seconds;
    }

    /** No trades, but the price goes on underneath. */
    public void silent(Instrument pair, int seconds) {
        streams.get(pair).silentSeconds = seconds;
    }

    /** The next second ends with one trade this far off, even if the pair is silent. */
    public void print(Instrument pair, double change) {
        streams.get(pair).print = change;
    }

    /** All trades of the next second, by time. */
    public List<Trade> next() {
        List<Trade> trades = new ArrayList<>();
        streams.values().forEach(stream -> stream.next(trades));
        trades.sort(Comparator.comparingLong(Trade::timeMs));
        nowMs += 1_000;
        return trades;
    }

    /**
     * 10 s bars of these pairs, which are of one exchange, for the minutes before now, as usual as
     * the trades to come.
     */
    public List<BarChunk> history(Collection<Instrument> pairs, int minutes) {
        String exchange = pairs.iterator().next().exchange();
        List<Map<Instrument, Bar[]>> blocks = new ArrayList<>();
        for (int i = 0; i < minutes; i++) {
            blocks.add(new HashMap<>());
        }
        for (Instrument pair : pairs) {
            Stream stream = streams.get(pair);
            double price = stream.price;
            for (Map<Instrument, Bar[]> block : blocks) {
                Bar[] bars = new Bar[6];
                for (int i = 5; i >= 0; i--) {
                    double volume = stream.volume * 10 * Math.exp(0.2 * random.nextGaussian() - 0.02);
                    bars[i] = new Bar(price, price, price, price, volume / 2, volume / 2, 10 * TRADES);
                    price *= Math.exp(stream.noise * Math.sqrt(10) * random.nextGaussian());
                }
                block.put(pair, bars);
            }
        }
        List<BarChunk> chunks = new ArrayList<>();
        for (int i = minutes - 1; i >= 0; i--) {
            chunks.add(new BarChunk(exchange, 10, nowMs - (i + 1) * 60_000L, blocks.get(i)));
        }
        return chunks;
    }

    /** The trades of these pairs in one second of a connection. */
    public static ClosedSecond closed(int connection, long startMs, Set<Instrument> pairs,
                                      List<Trade> trades, Set<Instrument> unknown) {
        Map<String, Instrument> bySymbol = new HashMap<>();
        pairs.forEach(pair -> bySymbol.put(pair.symbol(), pair));
        Map<Instrument, Bar> traded = new HashMap<>();
        for (Trade trade : trades) {
            Instrument pair = bySymbol.get(trade.symbol());
            if (pair != null && !unknown.contains(pair)) {
                traded.merge(pair, Bar.of(trade), Bar::then);
            }
        }
        return new ClosedSecond(EXCHANGE, connection, startMs, pairs, traded, unknown);
    }

    private final class Stream {
        final Instrument pair;
        final double volume;
        /** Of one second. */
        final double noise;
        double price;
        double step;
        int moveSeconds;
        double multiple;
        int busySeconds;
        int silentSeconds;
        double print;

        Stream(Instrument pair, double price, double volume, double noise) {
            this.pair = pair;
            this.price = price;
            this.volume = volume;
            this.noise = noise;
        }

        void next(List<Trade> trades) {
            double move = moveSeconds-- > 0 ? step : 0;
            double amount = busySeconds-- > 0 ? volume * multiple : volume;
            price *= Math.exp(move + noise * random.nextGaussian());
            boolean silent = silentSeconds-- > 0;
            for (int i = 0; i < TRADES; i++) {
                double at = price * (random.nextBoolean() ? 1 + noise / 4 : 1 - noise / 4);
                double size = amount / TRADES * (0.5 + random.nextDouble());
                Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
                if (!silent) {
                    trades.add(trade(at, size, side, i * 300L + random.nextInt(300)));
                }
            }
            if (print != 0) {
                trades.add(trade(price * (1 + print), volume, print > 0 ? Side.BUY : Side.SELL, 999));
                print = 0;
            }
        }

        private Trade trade(double at, double size, Side side, long offsetMs) {
            return new Trade(pair.exchange(), pair.symbol(), at, size / at, side, nowMs + offsetMs, ++lastId);
        }
    }
}

package com.itwillf.scanner.load;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

/**
 * A Binance under load, in a process of its own, so that its work is not counted as the scanner's.
 * Waits for a scanner to subscribe to every pair, then sends trades and prints how many.
 */
public final class LoadSource {

    private static final int PORT = 9000;
    private static final int BURST_MINUTE = 10;
    /** How long it goes on after the last trade, so that the scanner's last line has no gap in it. */
    private static final long STAY_MS = 90_000;
    /** Binance's own interval. */
    private static final Duration PING_INTERVAL = Duration.ofSeconds(20);

    /** More than the scanner asks for. */
    private static final Duration PAST = Duration.ofDays(3);

    private LoadSource() {
    }

    public static void main(String[] args) throws InterruptedException {
        Map<String, Integer> options = new HashMap<>(Map.of(
                "pairs", 3_000, "coins", 1_000, "rate", 5_000, "burst", 20_000, "minutes", 15));
        for (String arg : args) {
            String[] option = arg.replaceFirst("^--", "").split("=", 2);
            if (option.length < 2 || options.replace(option[0], Integer.valueOf(option[1])) == null) {
                throw new IllegalArgumentException("Unknown option " + arg + "; there are " + options);
            }
        }
        var market = new Market(options.get("pairs"), options.get("coins"));
        try (var binance = new FakeBinance(PORT)) {
            binance.pingEvery(PING_INTERVAL);
            // Recording 5,000 trades a second would cost more CPU than sending them.
            binance.recordCandles(false);
            binance.past(System.currentTimeMillis() - PAST.toMillis(), market.past(options.get("rate")));
            binance.list(market.instruments());
            print("Listing " + options.get("pairs") + " pairs on port " + PORT + ", waiting for a scanner");
            awaitSubscriptions(binance, market.instruments());
            print("All pairs are subscribed");
            long sent = 0;
            long start = System.nanoTime();
            for (int minute = 1; minute <= options.get("minutes"); minute++) {
                int rate = options.get(minute == BURST_MINUTE ? "burst" : "rate");
                sendForAMinute(binance, market, rate, start + (minute - 1) * 60_000_000_000L);
                sent += rate * 60L;
                print("minute=" + minute + " sent=" + rate * 60L);
            }
            print("Trades sent: " + sent);
            Thread.sleep(STAY_MS);
        }
    }

    private static void awaitSubscriptions(FakeBinance binance, Instrument[] instruments)
            throws InterruptedException {
        // A scanner with little CPU takes longer than FakeBinance waits.
        while (!Arrays.stream(instruments).allMatch(instrument -> IntStream.range(0, binance.connections())
                .anyMatch(index -> binance.isSubscribed(index, instrument.symbol())))) {
            Thread.sleep(200);
        }
    }

    /** Spread evenly over the minute. A source that is too slow sends the rest late and says so. */
    private static void sendForAMinute(FakeBinance binance, Market market, int rate, long start)
            throws InterruptedException {
        long count = rate * 60L;
        long sent = 0;
        while (sent < count) {
            long due = Math.min(count, (System.nanoTime() - start) * rate / 1_000_000_000L);
            for (; sent < due; sent++) {
                Order order = market.next();
                binance.trade(order.symbol(), order.price(), order.quantity(), order.takerSide(), order.id());
            }
            Thread.sleep(1);
        }
        long lateMs = (System.nanoTime() - start) / 1_000_000 - 60_000;
        if (lateMs > 1_000) {
            print("This source is too slow: " + lateMs + " ms late");
        }
    }

    private static void print(String line) {
        System.out.println(Instant.now() + " " + line);
    }

    /** A trade as Binance writes it. */
    record Order(String symbol, String price, String quantity, Side takerSide, long id) {
    }

    /**
     * Pairs whose prices move a tick at a time. A tenth of them get 80% of the trades. Each coin
     * trades against several dollar currencies, as on the real exchange. All coins are liquid, and
     * their number decides how much work the detection has with the market.
     */
    static final class Market {

        private static final double BUSY_SHARE = 0.8;
        /** As coins.yml has them. */
        private static final List<String> QUOTES = List.of("USDT", "USDC", "FDUSD", "TUSD");

        private final Random random = new Random(1);
        private final List<Pair> pairs = new ArrayList<>();
        private final int busy;

        Market(int count, int coins) {
            if (count > coins * QUOTES.size()) {
                throw new IllegalArgumentException("too few coins for " + count + " pairs");
            }
            for (int i = 0; i < count; i++) {
                pairs.add(new Pair("L%04d".formatted(i % coins), QUOTES.get(i / coins), random));
            }
            busy = Math.max(1, count / 10);
        }

        Instrument[] instruments() {
            return pairs.stream().map(pair -> new Instrument("binance", pair.symbol, pair.base, pair.quote))
                    .toArray(Instrument[]::new);
        }

        /**
         * Candles as this market would have made them at this rate, worked out from the symbol and the
         * minute alone.
         */
        FakeBinance.Past past(int rate) {
            Map<String, Past> bySymbol = new HashMap<>();
            for (int i = 0; i < pairs.size(); i++) {
                double trades = busy == pairs.size() ? rate * 60.0 / busy
                        : i < busy ? rate * 60 * BUSY_SHARE / busy
                        : rate * 60 * (1 - BUSY_SHARE) / (pairs.size() - busy);
                bySymbol.put(pairs.get(i).symbol, pairs.get(i).past(trades));
            }
            return (symbol, startMs) -> bySymbol.get(symbol).minute(startMs);
        }

        Order next() {
            int index = random.nextDouble() < BUSY_SHARE || busy == pairs.size()
                    ? random.nextInt(busy) : random.nextInt(busy, pairs.size());
            return pairs.get(index).next(random);
        }
    }

    /** The past of one pair. {@code spread} is the usual change in a minute. */
    private record Past(long seed, double price, double trades, double volume, double spread) {

        Bar minute(long startMs) {
            long bits = (seed + startMs / 60_000) * 0x9E3779B97F4A7C15L;
            bits = (bits ^ bits >>> 32) * 0xD6E8FEB86659FD93L;
            // Two numbers from -1 to 1.
            double one = (bits >> 32) / (double) (1L << 31);
            double other = (int) bits / (double) (1L << 31);
            double at = price * (1 + spread * one);
            double half = volume * (1 + other / 2) / 2;
            return new Bar(at, at, at, at, half, half, (int) Math.max(1, trades));
        }
    }

    private static final class Pair {

        private static final int BINANCE_DECIMALS = 8;

        final String base;
        final String quote;
        final String symbol;
        /** Decimals of the tick and of the lot. */
        private final int priceDecimals;
        private final int quantityDecimals;
        /** What a middling trade buys, in lots. */
        private final double usualLots;
        /** The best bid, in ticks. The best ask is one tick higher. */
        private long bid;
        private long id;

        Pair(String base, String quote, Random random) {
            this.base = base;
            this.quote = quote;
            symbol = base + quote;
            priceDecimals = random.nextInt(2, 7);
            bid = random.nextLong(500, 50_000);
            double price = bid / Math.pow(10, priceDecimals);
            // The lot is worth about a cent to ten cents, and a middling trade 100 USDT.
            quantityDecimals = Math.clamp((long) Math.ceil(Math.log10(price) + 1), 0, 6);
            usualLots = 100 / price * Math.pow(10, quantityDecimals);
        }

        Past past(double tradesPerMinute) {
            double price = bid / Math.pow(10, priceDecimals);
            // Three trades in ten move the price by a tick. The mean trade is e^(1.5²/2) middling ones.
            return new Past(symbol.hashCode() * 31L, price, tradesPerMinute,
                    tradesPerMinute * 100 * Math.exp(1.125), Math.sqrt(0.3 * tradesPerMinute) / bid);
        }

        Order next(Random random) {
            double move = random.nextDouble();
            if (move < 0.15) {
                bid++;
            } else if (move < 0.3 && bid > 100) {
                bid--;
            }
            boolean buy = random.nextBoolean();
            long lots = Math.max(1, Math.round(usualLots * Math.exp(1.5 * random.nextGaussian())));
            return new Order(symbol, text(buy ? bid + 1 : bid, priceDecimals), text(lots, quantityDecimals),
                    buy ? Side.BUY : Side.SELL, ++id);
        }

        private static String text(long units, int decimals) {
            return BigDecimal.valueOf(units, decimals).setScale(BINANCE_DECIMALS).toPlainString();
        }
    }
}

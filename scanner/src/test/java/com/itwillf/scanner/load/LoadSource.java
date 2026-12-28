package com.itwillf.scanner.load;

import com.itwillf.adapters.testing.FakeBinance;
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

    private LoadSource() {
    }

    public static void main(String[] args) throws InterruptedException {
        Map<String, Integer> options = new HashMap<>(Map.of(
                "pairs", 3_000, "rate", 5_000, "burst", 20_000, "minutes", 15));
        for (String arg : args) {
            String[] option = arg.replaceFirst("^--", "").split("=", 2);
            if (option.length < 2 || options.replace(option[0], Integer.valueOf(option[1])) == null) {
                throw new IllegalArgumentException("Unknown option " + arg + "; there are " + options);
            }
        }
        var market = new Market(options.get("pairs"));
        try (var binance = new FakeBinance(PORT)) {
            binance.pingEvery(PING_INTERVAL);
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

    /** Pairs whose prices move a tick at a time. A tenth of them get 80% of the trades. */
    static final class Market {

        private static final double BUSY_SHARE = 0.8;

        private final Random random = new Random(1);
        private final List<Pair> pairs = new ArrayList<>();
        private final int busy;

        Market(int count) {
            for (int i = 0; i < count; i++) {
                pairs.add(new Pair("L%04d".formatted(i), random));
            }
            busy = Math.max(1, count / 10);
        }

        Instrument[] instruments() {
            return pairs.stream().map(pair -> new Instrument("binance", pair.symbol, pair.base, "USDT"))
                    .toArray(Instrument[]::new);
        }

        Order next() {
            int index = random.nextDouble() < BUSY_SHARE || busy == pairs.size()
                    ? random.nextInt(busy) : random.nextInt(busy, pairs.size());
            return pairs.get(index).next(random);
        }
    }

    private static final class Pair {

        private static final int BINANCE_DECIMALS = 8;

        final String base;
        final String symbol;
        /** Decimals of the tick and of the lot. */
        private final int priceDecimals;
        private final int quantityDecimals;
        /** What a middling trade buys, in lots. */
        private final double usualLots;
        /** The best bid, in ticks. The best ask is one tick higher. */
        private long bid;
        private long id;

        Pair(String base, Random random) {
            this.base = base;
            symbol = base + "USDT";
            priceDecimals = random.nextInt(2, 7);
            bid = random.nextLong(500, 50_000);
            double price = bid / Math.pow(10, priceDecimals);
            // The lot is worth about a cent to ten cents, and a middling trade 100 USDT.
            quantityDecimals = Math.clamp((long) Math.ceil(Math.log10(price) + 1), 0, 6);
            usualLots = 100 / price * Math.pow(10, quantityDecimals);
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

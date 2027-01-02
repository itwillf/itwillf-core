package com.itwillf.scanner.load;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.FakeBybit;
import com.itwillf.adapters.testing.LocalServer;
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
 * A Binance under load, and a Bybit beside it if {@code --bybit-pairs} is given, in a process of its own,
 * so that its work is not counted as the scanner's. Waits for a scanner to subscribe to every pair, then
 * sends trades and prints how many.
 */
public final class LoadSource {

    private static final int PORT = 9000;
    private static final int BYBIT_PORT = 9001;
    private static final int BURST_MINUTE = 10;
    /** Of each minute, the start of the one with Bybit's burst. */
    private static final int BURST_SECOND = 30;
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
                "pairs", 3_000, "coins", 1_000, "rate", 5_000, "burst", 20_000, "minutes", 15,
                "bybit-pairs", 0, "bybit-rate", 1_000, "bybit-burst", 10_000));
        for (String arg : args) {
            String[] option = arg.replaceFirst("^--", "").split("=", 2);
            if (option.length < 2 || options.replace(option[0], Integer.valueOf(option[1])) == null) {
                throw new IllegalArgumentException("Unknown option " + arg + "; there are " + options);
            }
        }
        var market = new Market(options.get("pairs"), options.get("coins"));
        int bybitPairs = options.get("bybit-pairs");
        // The same coins at the same prices, so that the scanner joins them.
        Market bybitMarket = bybitPairs == 0 ? null : market.first(bybitPairs);
        var bybitRate = new Rate(options.get("bybit-rate"), options.get("bybit-burst"));
        try (var binance = new FakeBinance(PORT); var bybit = bybitPairs == 0 ? null : new FakeBybit(BYBIT_PORT)) {
            binance.pingEvery(PING_INTERVAL);
            // Recording 5,000 trades a second would cost more CPU than sending them.
            binance.recordCandles(false);
            long pastFromMs = System.currentTimeMillis() - PAST.toMillis();
            binance.past(pastFromMs, market.past(options.get("rate")));
            binance.list(market.instruments("binance"));
            print("Listing " + options.get("pairs") + " pairs on port " + PORT + ", waiting for a scanner");
            if (bybit != null) {
                bybit.recordCandles(false);
                bybit.past(pastFromMs, bybitMarket.past(options.get("bybit-rate")));
                bybit.list(bybitMarket.instruments("bybit"));
                print("Listing " + bybitPairs + " pairs of Bybit on port " + BYBIT_PORT);
                awaitSubscriptions(bybit, bybitMarket.instruments("bybit"));
            }
            awaitSubscriptions(binance, market.instruments("binance"));
            print("All pairs are subscribed");
            long sent = 0;
            long bybitSent = 0;
            // With the clock, so that a burst is within one second of it.
            Thread.sleep(1_000 - System.currentTimeMillis() % 1_000);
            long start = System.nanoTime();
            for (int minute = 1; minute <= options.get("minutes"); minute++) {
                int rate = options.get(minute == BURST_MINUTE ? "burst" : "rate");
                List<Feed> feeds = new ArrayList<>(List.of(new Feed(binance, market, new Rate(rate, rate))));
                if (bybit != null) {
                    feeds.add(new Feed(bybit, bybitMarket, bybitRate));
                    bybitSent += bybitRate.ofAMinute();
                }
                sendForAMinute(feeds, start + (minute - 1) * 60_000_000_000L);
                sent += rate * 60L;
                print("minute=" + minute + " sent=" + rate * 60L
                        + (bybit == null ? "" : " bybit=" + bybitRate.ofAMinute()));
            }
            print("Trades sent: " + sent + (bybit == null ? "" : ", and on Bybit: " + bybitSent));
            Thread.sleep(STAY_MS);
        }
    }

    private static void awaitSubscriptions(LocalServer exchange, Instrument[] instruments)
            throws InterruptedException {
        // A scanner with little CPU takes longer than LocalServer waits.
        while (!Arrays.stream(instruments).allMatch(instrument -> IntStream.range(0, exchange.connections())
                .anyMatch(index -> exchange.isSubscribed(index, instrument.symbol())))) {
            Thread.sleep(200);
        }
    }

    /** Trades in a second, and in the one second of each minute that has more. */
    private record Rate(int usual, int burst) {

        /** How many of a minute's trades are to be sent by then. */
        long due(long nanos) {
            double seconds = Math.clamp(nanos / 1e9, 0, 60);
            return (long) (usual * seconds + (burst - usual) * Math.clamp(seconds - BURST_SECOND, 0, 1));
        }

        long ofAMinute() {
            return due(60_000_000_000L);
        }
    }

    /** What is sent on one exchange in a minute. */
    private static final class Feed {

        private final LocalServer exchange;
        private final Market market;
        private final Rate rate;
        private long sent;

        Feed(LocalServer exchange, Market market, Rate rate) {
            this.exchange = exchange;
            this.market = market;
            this.rate = rate;
        }

        /** Returns whether that was all. */
        boolean sendDue(long nanos) {
            for (long due = rate.due(nanos); sent < due; sent++) {
                Order order = market.next();
                exchange.trade(order.symbol(), order.price(), order.quantity(), order.takerSide(), order.id());
            }
            return sent == rate.ofAMinute();
        }
    }

    /** At an even rate, apart from the bursts. A source that is too slow sends the rest late and says so. */
    private static void sendForAMinute(List<Feed> feeds, long start) throws InterruptedException {
        for (boolean done = false; !done; Thread.sleep(1)) {
            done = true;
            for (Feed feed : feeds) {
                done &= feed.sendDue(System.nanoTime() - start);
            }
        }
        long lateMs = (System.nanoTime() - start) / 1_000_000 - 60_000;
        if (lateMs > 1_000) {
            print("This source is too slow: " + lateMs + " ms late");
        }
    }

    private static void print(String line) {
        System.out.println(Instant.now() + " " + line);
    }

    /** A trade as the exchange writes it. */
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
        private final List<Pair> pairs;
        /** The last trade id of each pair. */
        private final long[] ids;
        private final int busy;

        Market(int count, int coins) {
            this(pairs(count, coins));
        }

        private Market(List<Pair> pairs) {
            this.pairs = pairs;
            ids = new long[pairs.size()];
            busy = Math.max(1, pairs.size() / 10);
        }

        private static List<Pair> pairs(int count, int coins) {
            if (count > coins * QUOTES.size()) {
                throw new IllegalArgumentException("too few coins for " + count + " pairs");
            }
            var random = new Random(1);
            List<Pair> pairs = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                pairs.add(new Pair("L%04d".formatted(i % coins), QUOTES.get(i / coins), random));
            }
            return pairs;
        }

        /** Another exchange with these pairs, whose prices are the same: what trades here moves them too. */
        Market first(int count) {
            if (count > pairs.size()) {
                throw new IllegalArgumentException("more pairs on Bybit than on Binance");
            }
            return new Market(pairs.subList(0, count));
        }

        Instrument[] instruments(String exchange) {
            return pairs.stream().map(pair -> new Instrument(exchange, pair.symbol, pair.base, pair.quote))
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
            return pairs.get(index).next(random, ++ids[index]);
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

        Order next(Random random, long id) {
            double move = random.nextDouble();
            if (move < 0.15) {
                bid++;
            } else if (move < 0.3 && bid > 100) {
                bid--;
            }
            boolean buy = random.nextBoolean();
            long lots = Math.max(1, Math.round(usualLots * Math.exp(1.5 * random.nextGaussian())));
            return new Order(symbol, text(buy ? bid + 1 : bid, priceDecimals), text(lots, quantityDecimals),
                    buy ? Side.BUY : Side.SELL, id);
        }

        private static String text(long units, int decimals) {
            return BigDecimal.valueOf(units, decimals).setScale(BINANCE_DECIMALS).toPlainString();
        }
    }
}

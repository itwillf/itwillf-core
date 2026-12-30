package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.common.RateLimitedException;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Instrument;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BinanceRestTest {

    private final AtomicReference<String> asked = new AtomicReference<>();
    private final AtomicReference<String> query = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final CountDownLatch done = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private volatile int status = 200;
    private String body = "{\"symbols\":[]}";
    private volatile String retryAfter;
    /** Where the server stops answering: never, before the headers or half way through the body. */
    private Stall stall = Stall.NONE;

    private enum Stall { NONE, HEADERS, BODY }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            asked.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            query.set(exchange.getRequestURI().getQuery());
            requests.incrementAndGet();
            if (stall == Stall.HEADERS) {
                await();
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                if (stall == Stall.BODY) {
                    out.write(bytes, 0, bytes.length / 2);
                    out.flush();
                    await();
                } else {
                    out.write(bytes);
                }
            }
        });
        server.setExecutor(threads);
        server.start();
    }

    @AfterEach
    void stop() {
        done.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    private void await() {
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private URI address() {
        return URI.create("http://localhost:" + server.getAddress().getPort());
    }

    private List<Instrument> instruments() throws IOException, InterruptedException {
        return new BinanceRest(address(), 3_000).instruments();
    }

    private static Instrument pair(String base, String quote) {
        return new Instrument("binance", base + quote, base, quote);
    }

    @Test
    void asksForTradingPairsOnly() throws Exception {
        instruments();

        assertEquals("GET /api/v3/exchangeInfo?symbolStatus=TRADING&showPermissionSets=false", asked.get());
    }

    @Test
    void readsPairs() throws Exception {
        try (var in = getClass().getResourceAsStream("/binance/exchangeInfo.json")) {
            body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertEquals(List.of(pair("ETH", "BTC"), pair("币安人生", "USDT"), pair("USDC", "USDT"),
                pair("BTCUP", "USDT")), instruments());
    }

    @Test
    void readsAnEmptyList() throws Exception {
        assertEquals(List.of(), instruments());
    }

    @Test
    void leavesOutPairsWithoutSpotTrading() throws Exception {
        body = symbols(
                symbol("AAAUSDT", "AAA", "TRADING", false),
                symbol("BBBUSDT", "BBB", "BREAK", true),
                "{\"symbol\":\"CCCUSDT\",\"baseAsset\":\"CCC\",\"quoteAsset\":\"USDT\"}",
                symbol("DDDUSDT", "DDD", "TRADING", true));

        assertEquals(List.of(pair("DDD", "USDT")), instruments());
    }

    @Test
    void skipsAPairWithAnImpossibleName() throws Exception {
        body = symbols(
                symbol("A\\u0000B", "A", "TRADING", true),
                symbol("\\ud800USDT", "\\ud800", "TRADING", true),
                symbol("", "E", "TRADING", true),
                "{\"status\":\"TRADING\",\"isSpotTradingAllowed\":true,\"symbol\":{\"a\":1},\"baseAsset\":null}",
                "7",
                symbol("DDDUSDT", "DDD", "TRADING", true));

        assertEquals(List.of(pair("DDD", "USDT")), instruments());
    }

    @Test
    void reportsHowLongToWait() {
        for (int limited : new int[] {429, 418}) {
            status = limited;
            retryAfter = "30";
            assertEquals(Duration.ofSeconds(30), rateLimit().retryAfter());
            for (String useless : new String[] {null, "Wed, 21 Oct 2026 07:28:00 GMT", "-5"}) {
                retryAfter = useless;
                assertEquals(Duration.ofSeconds(60), rateLimit().retryAfter(), useless);
            }
        }
    }

    @Test
    void waitsNoLongerThanTheLongestBan() {
        status = 418;
        retryAfter = "259200";
        assertEquals(Duration.ofDays(3), rateLimit().retryAfter());
        for (String tooLong : new String[] {"259201", "9223372036854775807", "99999999999999999999"}) {
            retryAfter = tooLong;
            assertEquals(Duration.ofDays(3), rateLimit().retryAfter(), tooLong);
        }
    }

    private RateLimitedException rateLimit() {
        return assertThrows(RateLimitedException.class, this::instruments);
    }

    @Test
    void namesAnyOtherStatus() {
        status = 503;

        IOException thrown = assertThrows(IOException.class, this::instruments);

        assertTrue(thrown.getMessage().contains("503"), thrown.getMessage());
    }

    @Test
    void refusesAPairListThatIsNotOne() {
        for (String bad : new String[] {"", "<html>", "{\"symbols\":[", "[]", "{}", "{\"symbols\":{}}",
                "{\"symbols\":[{\"symbol\":\"ETH"}) {
            body = bad;
            assertThrows(IOException.class, this::instruments, bad);
        }
    }

    @Test
    void whatItThrowsDoesNotQuoteTheInput() {
        for (String bad : new String[] {"\u001b[31m", "{\"symbols\":x\u001b[31m}"}) {
            body = bad;
            IOException thrown = assertThrows(IOException.class, this::instruments, bad);
            assertNull(thrown.getCause(), bad);
            assertFalse(thrown.getMessage().contains("\u001b"), bad);
        }
    }

    @Test
    void givesUpOnAServerThatHangs() {
        body = symbols(symbol("DDDUSDT", "DDD", "TRADING", true));
        for (Stall where : new Stall[] {Stall.HEADERS, Stall.BODY}) {
            stall = where;
            BinanceRest rest = new BinanceRest(address(), 3_000, Duration.ofSeconds(1), Duration.ofMillis(300));

            assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(IOException.class, rest::instruments), where.name());
        }
    }

    @Test
    void stopsWhenInterruptedInTheBody() throws Exception {
        body = symbols(symbol("DDDUSDT", "DDD", "TRADING", true));
        stall = Stall.BODY;
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread reader = new Thread(() -> thrown.set(assertThrows(Throwable.class, this::instruments)));
        reader.start();
        Thread.sleep(500);

        reader.interrupt();
        reader.join(5_000);

        assertEquals(InterruptedException.class, thrown.get().getClass());
    }

    private static final long MINUTE = 1_800_000_000_000L;

    private Candles candles() throws IOException, InterruptedException {
        return new BinanceRest(address(), 3_000).candles(pair("ETH", "BTC"), MINUTE, MINUTE + 120_000);
    }

    /** A kline as Binance sends it: the fields that are not read are there too. */
    private static String kline(long start, String open, String high, String low, String close,
            String quote, int trades, String takerBuyQuote) {
        return "[" + start + ",\"" + open + "\",\"" + high + "\",\"" + low + "\",\"" + close
                + "\",\"7.00000000\"," + (start + 59_999) + ",\"" + quote + "\"," + trades
                + ",\"3.00000000\",\"" + takerBuyQuote + "\",\"0\"]";
    }

    @Test
    void readsCandles() throws Exception {
        body = "[" + kline(MINUTE, "2.00000000", "2.50000000", "1.50000000", "2.25000000",
                "100.00000000", 9, "60.00000000") + ","
                + kline(MINUTE + 60_000, "2.25", "2.25", "2.25", "2.25", "0.00000000", 0, "0.00000000") + "]";

        Candles candles = candles();

        assertEquals("GET /api/v3/klines?symbol=ETHBTC&interval=1m&startTime=" + MINUTE
                + "&endTime=" + (MINUTE + 119_999) + "&limit=1000", asked.get());
        assertEquals(pair("ETH", "BTC"), candles.pair());
        assertEquals(Map.of(MINUTE, new Bar(2.0, 2.5, 1.5, 2.25, 60.0, 40.0, 9),
                MINUTE + 60_000, Bar.NONE), candles.minutes());
    }

    @Test
    void neverReportsNegativeSellerVolume() throws Exception {
        body = "[" + kline(MINUTE, "2", "2", "2", "2", "10.0", 1, "10.00000001") + "]";

        assertEquals(0.0, candles().minutes().get(MINUTE).sellVolume());
    }

    @Test
    void encodesTheSymbol() throws Exception {
        body = "[]";

        new BinanceRest(address(), 3_000).candles(pair("币安人生", "USDT"), MINUTE, MINUTE + 60_000);

        assertEquals("symbol=币安人生USDT&interval=1m&startTime=" + MINUTE + "&endTime=" + (MINUTE + 59_999)
                + "&limit=1000", query.get());
    }

    @Test
    void rejectsACandleThatMakesNoSense() {
        for (String bad : new String[] {
                "[" + kline(MINUTE, "-2", "2", "2", "2", "10", 1, "5") + "]",
                "[" + kline(MINUTE, "2", "NaN", "2", "2", "10", 1, "5") + "]",
                "[" + kline(MINUTE, "2", "2", "0", "2", "10", 1, "5") + "]",
                "[" + kline(MINUTE, "2", "2", "2", "Infinity", "10", 1, "5") + "]",
                "[" + kline(MINUTE, "2", "2", "2", "2", "-10", 1, "5") + "]",
                "[" + kline(MINUTE, "2", "2", "2", "2", "10", 1, "x") + "]",
                "[" + kline(MINUTE, "2", "2", "2", "2", "10", -1, "5") + "]",
                "[" + kline(MINUTE + 1, "2", "2", "2", "2", "10", 1, "5") + "]",
                "[[" + MINUTE + ",\"2\"]]", "[7]", "{}", "", "[", "<html>"}) {
            body = bad;
            assertThrows(IOException.class, this::candles, bad);
        }
    }

    @Test
    void asksForTheFirstMinuteEverTraded() throws Exception {
        BinanceRest rest = new BinanceRest(address(), 3_000);
        body = "[" + kline(MINUTE, "2", "2", "2", "2", "10", 1, "5") + "]";

        assertEquals(OptionalLong.of(MINUTE), rest.firstTradedMs(pair("ETH", "BTC")));
        assertEquals("GET /api/v3/klines?symbol=ETHBTC&interval=1m&startTime=0&limit=1", asked.get());

        body = "[]";
        assertEquals(OptionalLong.empty(), rest.firstTradedMs(pair("ETH", "BTC")));
    }

    @Test
    void rateLimitStopsEveryRequest() throws Exception {
        BinanceRest rest = new BinanceRest(address(), 3_000);
        status = 429;
        retryAfter = "2";
        long before = System.nanoTime();
        assertThrows(RateLimitedException.class,
                () -> rest.candles(pair("ETH", "BTC"), MINUTE, MINUTE + 60_000));
        status = 200;
        retryAfter = null;
        body = "[]";

        Future<?> candle = threads.submit(() -> rest.firstTradedMs(pair("ETH", "BTC")));
        Future<?> list = threads.submit(() -> {
            try {
                return rest.instruments();
            } catch (IOException e) {
                return e; // The body is not a pair list. Only the request matters here.
            }
        });
        Thread.sleep(1_500);
        assertEquals(1, requests.get());

        candle.get(10, TimeUnit.SECONDS);
        list.get(10, TimeUnit.SECONDS);
        assertEquals(3, requests.get());
        assertTrue(System.nanoTime() - before >= Duration.ofSeconds(2).toNanos());
    }

    @Test
    void aRateLimitedPairListStopsCandlesToo() throws Exception {
        BinanceRest rest = new BinanceRest(address(), 3_000);
        status = 418;
        retryAfter = "30";
        assertThrows(RateLimitedException.class, rest::instruments);

        Future<?> candle = threads.submit(() -> rest.firstTradedMs(pair("ETH", "BTC")));
        Thread.sleep(500);
        assertEquals(1, requests.get());

        rest.close();
        ExecutionException thrown = assertThrows(ExecutionException.class, () -> candle.get(5, TimeUnit.SECONDS));
        assertEquals(InterruptedException.class, thrown.getCause().getClass());
    }

    @Test
    void givesUpOnCandlesThatStall() {
        body = "[" + kline(MINUTE, "2", "2", "2", "2", "10", 1, "5") + "]";
        stall = Stall.BODY;
        BinanceRest rest = new BinanceRest(address(), 3_000, Duration.ofSeconds(1), Duration.ofMillis(300));

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(IOException.class,
                () -> rest.candles(pair("ETH", "BTC"), MINUTE, MINUTE + 60_000)));
    }

    private static String symbols(String... symbols) {
        return "{\"symbols\":[" + String.join(",", symbols) + "]}";
    }

    private static String symbol(String symbol, String base, String status, boolean spot) {
        return "{\"symbol\":\"" + symbol + "\",\"status\":\"" + status + "\",\"baseAsset\":\"" + base
                + "\",\"quoteAsset\":\"USDT\",\"isSpotTradingAllowed\":" + spot + "}";
    }
}

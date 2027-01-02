package com.itwillf.adapters.bybit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.common.RateLimitedException;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BybitRestTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MINUTE = NOW;
    private static final Instrument PAIR = pair("ETH", "BTC");

    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    /** The answers in order; after the last, that one again. */
    private final Queue<String> bodies = new ConcurrentLinkedQueue<>();
    private final AtomicLong nanos = new AtomicLong();
    private HttpServer server;
    private volatile String lastBody = "";
    private volatile int status = 200;
    private volatile String resetHeader;
    private BybitRest rest;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().toString());
            if (!bodies.isEmpty()) {
                lastBody = bodies.remove();
            }
            byte[] bytes = lastBody.getBytes(StandardCharsets.UTF_8);
            if (resetHeader != null) {
                exchange.getResponseHeaders().add("X-Bapi-Limit-Reset-Timestamp", resetHeader);
            }
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.setExecutor(threads);
        server.start();
        rest = new BybitRest(URI.create("http://localhost:" + server.getAddress().getPort()), 1_200,
                Set.of("AAPLX"), nanos::get, () -> NOW + nanos.get() / 1_000_000);
    }

    @AfterEach
    void stop() {
        rest.close();
        server.stop(0);
        threads.shutdownNow();
    }

    private static Instrument pair(String base, String quote) {
        return new Instrument("bybit", base + quote, base, quote);
    }

    private static String list(String... entries) {
        return "{\"retCode\":0,\"retMsg\":\"OK\",\"result\":{\"category\":\"spot\",\"list\":["
                + String.join(",", entries) + "]},\"retExtInfo\":{},\"time\":1}";
    }

    private static String error(int code) {
        return "{\"retCode\":" + code + ",\"retMsg\":\"bad\\n thing\",\"result\":{},\"retExtInfo\":{},\"time\":1}";
    }

    private static String candle(long start, String open, String high, String low, String close, String turnover) {
        return "[\"" + start + "\",\"" + open + "\",\"" + high + "\",\"" + low + "\",\"" + close + "\",\"7\",\""
                + turnover + "\"]";
    }

    /** A candle that had trades. */
    private static String traded(long start) {
        return candle(start, "2", "2", "2", "2", "10");
    }

    private static String quiet(long start) {
        return candle(start, "2", "2", "2", "2", "0");
    }

    private Map<Long, Bar> candles() throws IOException, InterruptedException {
        return rest.candles(PAIR, MINUTE, MINUTE + 180_000).minutes();
    }

    @Test
    void readsThePairsThatTrade() throws Exception {
        try (var in = getClass().getResourceAsStream("/bybit/instruments.json")) {
            lastBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        // BTCUSDC is in the file too, and closed.
        assertEquals(List.of(pair("BTC", "USDT"), pair("ETH", "BTC"), pair("ETH", "USDC"), pair("BTC", "EUR"),
                pair("AAPLX", "USDT"), pair("NYM", "USDT"), pair("AVAX", "USDT"), pair("HOODX", "USDT")),
                rest.instruments());
        assertEquals(List.of("/v5/market/instruments-info?category=spot"), asked);
    }

    @Test
    void skipsAPairWithAnImpossibleName() throws Exception {
        String good = "{\"symbol\":\"DDDUSDT\",\"baseCoin\":\"DDD\",\"quoteCoin\":\"USDT\",\"status\":\"Trading\"}";
        lastBody = list(good.replace("DDDUSDT", "A\\u0000B"), good.replace("\"DDD\"", "null"),
                good.replace("\"USDT\"", "\"\\ud800\""), "7", good);

        assertEquals(List.of(pair("DDD", "USDT")), rest.instruments());
    }

    @Test
    void anErrorCodeIsAFailure() {
        lastBody = error(10001);

        IOException thrown = assertThrows(IOException.class, rest::instruments);

        assertTrue(thrown.getMessage().contains("10001"), thrown.getMessage());
        assertFalse(thrown.getMessage().contains("\n"), thrown.getMessage());
        assertFalse(thrown instanceof RateLimitedException);
        assertThrows(IOException.class, this::candles);
    }

    @Test
    void refusesAnAnswerThatIsNotOne() {
        for (String bad : new String[] {"", "<html>", "[]", "{}", "{\"retCode\":0}", "{\"retCode\":0,\"result\":{}}",
                "{\"retCode\":0,\"result\":{\"list\":{}}}", "{\"result\":{\"list\":[]}}",
                "{\"retCode\":\"0\",\"result\":{\"list\":[]}}", "{\"retCode\":0,\"result\":{\"list\":["}) {
            lastBody = bad;
            assertThrows(IOException.class, rest::instruments, bad);
            assertThrows(IOException.class, this::candles, bad);
        }
    }

    /** Asks for candles and for the pair list, and finds out when they are let through. */
    private void assertBlockedFor(Duration time) throws Exception {
        int before = asked.size();
        status = 200;
        resetHeader = null;
        lastBody = list();
        Future<?> candles = threads.submit(this::candles);
        Future<?> pairs = threads.submit(() -> rest.instruments());
        nanos.addAndGet(time.toNanos() - 1);
        Thread.sleep(300);
        assertEquals(before, asked.size());

        nanos.addAndGet(1);
        candles.get(10, TimeUnit.SECONDS);
        pairs.get(10, TimeUnit.SECONDS);
        assertEquals(before + 2, asked.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {10006, 10018})
    void tooManyRequestsStopAllUntilTheTimeThatBybitGives(int code) throws Exception {
        lastBody = error(code);
        resetHeader = String.valueOf(NOW + 5_000);

        assertEquals(Duration.ofSeconds(5),
                assertThrows(RateLimitedException.class, this::candles).retryAfter());
        assertBlockedFor(Duration.ofSeconds(5));
    }

    @Test
    void tooManyRequestsStopAllForASecondAtLeastAndTenMinutesAtMost() throws Exception {
        for (String header : new String[] {null, "", "soon", "-5", String.valueOf(NOW - 1), String.valueOf(NOW + 20)}) {
            nanos.set(0);
            status = 200;
            lastBody = error(10006);
            resetHeader = header;
            BybitRest fresh = new BybitRest(URI.create("http://localhost:" + server.getAddress().getPort()),
                    1_200, Set.of(), nanos::get, () -> NOW);
            assertEquals(Duration.ofSeconds(1),
                    assertThrows(RateLimitedException.class, fresh::instruments, header).retryAfter());
            resetHeader = "9223372036854775807";
            nanos.set(Duration.ofSeconds(1).toNanos());
            assertEquals(Duration.ofMinutes(10),
                    assertThrows(RateLimitedException.class, fresh::instruments).retryAfter());
            fresh.close();
        }
    }

    @Test
    void aRefusalStopsAllForTenMinutes() throws Exception {
        for (int refused : new int[] {403, 429}) {
            status = refused;
            assertEquals(Duration.ofMinutes(10),
                    assertThrows(RateLimitedException.class, rest::instruments).retryAfter());
            assertBlockedFor(Duration.ofMinutes(10));
        }
    }

    @Test
    void anyOtherStatusIsAFailure() {
        status = 503;

        IOException thrown = assertThrows(IOException.class, rest::instruments);

        assertTrue(thrown.getMessage().contains("503"), thrown.getMessage());
    }

    /** As Bybit sends them: newest first, and a minute without trades has the last price. */
    @Test
    void readsCandles() throws Exception {
        lastBody = list(candle(MINUTE + 120_000, "2.25", "3", "2.25", "3", "30.5"), quiet(MINUTE + 60_000),
                candle(MINUTE, "2", "2.5", "1.5", "2.25", "100"));

        Map<Long, Bar> minutes = candles();

        assertEquals(List.of("/v5/market/kline?category=spot&symbol=ETHBTC&interval=1&start=" + MINUTE + "&end="
                + (MINUTE + 179_999) + "&limit=1000"), asked);
        assertEquals(List.of(MINUTE, MINUTE + 60_000, MINUTE + 120_000), new ArrayList<>(minutes.keySet()));
        assertEquals(List.of(new Bar(2.0, 2.5, 1.5, 2.25, 50.0, 50.0, 1), Bar.NONE,
                new Bar(2.25, 3.0, 2.25, 3.0, 15.25, 15.25, 1)), new ArrayList<>(minutes.values()));
    }

    @Test
    void dropsCandlesOutsideTheRange() throws Exception {
        lastBody = list(traded(MINUTE + 180_000), traded(MINUTE + 60_000), traded(MINUTE - 60_000));

        assertEquals(List.of(MINUTE + 60_000), new ArrayList<>(candles().keySet()));
    }

    @Test
    void asksForNothingIfTheRangeIsEmpty() throws Exception {
        assertEquals(Map.of(), rest.candles(PAIR, MINUTE, MINUTE).minutes());
        assertEquals(List.of(), asked);
    }

    @Test
    void encodesTheSymbol() throws Exception {
        lastBody = list();

        rest.candles(pair("币安人生&", "USDT"), MINUTE, MINUTE + 60_000);

        assertTrue(asked.getFirst().contains("&symbol=%E5%B8%81%E5%AE%89%E4%BA%BA%E7%94%9F%26USDT&"),
                asked.toString());
    }

    @Test
    void rejectsACandleThatMakesNoSense() {
        for (String bad : new String[] {
                candle(MINUTE, "-2", "2", "2", "2", "10"), candle(MINUTE, "2", "NaN", "2", "2", "10"),
                candle(MINUTE, "2", "2", "0", "2", "10"), candle(MINUTE, "2", "2", "2", "Infinity", "10"),
                candle(MINUTE, "2", "2", "2", "2", "-10"), candle(MINUTE, "2", "2", "2", "2", "x"),
                candle(MINUTE, "2", "2", "-2", "2", "0"), candle(MINUTE, "2", "2", "2", "NaN", "0"),
                candle(MINUTE + 1, "2", "2", "2", "2", "10"), "[\"" + MINUTE + "\",\"2\"]", "7", "{}", "[]"}) {
            lastBody = list(bad);
            assertThrows(IOException.class, this::candles, bad);
        }
    }

    private static final long DAY = 86_400_000;
    private static final long HOUR = 3_600_000;
    /** 1 July 2025, 00:00 UTC. */
    private static final long JULY = 1_751_328_000_000L;

    @Test
    void findsTheFirstTradeInFourSteps() throws Exception {
        long day = JULY + 3 * DAY;
        long hour = day + 14 * HOUR;
        bodies.addAll(List.of(list(traded(JULY + 31 * DAY), traded(JULY)),
                list(traded(day + DAY), traded(day), quiet(JULY)),
                list(traded(hour + HOUR), traded(hour), quiet(day)),
                list(traded(hour + 9 * 60_000), traded(hour + 5 * 60_000), quiet(hour))));

        assertEquals(OptionalLong.of(hour + 5 * 60_000), rest.firstTradedMs(PAIR));

        String kline = "/v5/market/kline?category=spot&symbol=ETHBTC&interval=";
        assertEquals(List.of(kline + "M&start=0&limit=1000",
                kline + "D&start=" + JULY + "&end=" + (JULY + 31 * DAY - 1) + "&limit=1000",
                kline + "60&start=" + day + "&end=" + (day + DAY - 1) + "&limit=1000",
                kline + "1&start=" + hour + "&end=" + (hour + HOUR - 1) + "&limit=1000"), asked);
    }

    @Test
    void aPairWithoutTradesHasNoFirstOne() throws Exception {
        lastBody = list();
        assertEquals(OptionalLong.empty(), rest.firstTradedMs(PAIR));
        lastBody = list(quiet(JULY));
        assertEquals(OptionalLong.empty(), rest.firstTradedMs(PAIR));
        assertEquals(2, asked.size());
    }

    /** NOW is in January 2027. */
    @Test
    void anOldPairNeedsNoExactStart() throws Exception {
        long day = JULY + 3 * DAY;
        bodies.addAll(List.of(list(traded(JULY)), list(quiet(JULY))));
        assertEquals(OptionalLong.of(JULY), rest.firstTradedMs(PAIR));
        bodies.addAll(List.of(list(traded(JULY)), list(traded(day)), list()));
        assertEquals(OptionalLong.of(day), rest.firstTradedMs(PAIR));
        bodies.addAll(List.of(list(traded(JULY)), list(traded(day)), list(traded(day + HOUR)), list()));
        assertEquals(OptionalLong.of(day + HOUR), rest.firstTradedMs(PAIR));
    }

    @Test
    void candlesOfANewPairThatContradictEachOtherAreAFailure() {
        long day = NOW / DAY * DAY;
        long month = 1_798_761_600_000L; // 1 January 2027, 00:00 UTC.
        bodies.addAll(List.of(list(traded(month)), list()));
        assertThrows(IOException.class, () -> rest.firstTradedMs(PAIR));
        bodies.addAll(List.of(list(traded(month)), list(traded(day)), list()));
        assertThrows(IOException.class, () -> rest.firstTradedMs(PAIR));
    }

    @Test
    void whatItThrowsDoesNotQuoteTheInput() {
        lastBody = list(candle(MINUTE, "1\\u001b[31m\\n", "2", "2", "2", "10"));

        assertNull(assertThrows(IOException.class, this::candles).getCause());
        assertDoesNotQuote("\u001b[31m");
        assertDoesNotQuote("{\"retCode\":x\u001b[31m}");
    }

    private void assertDoesNotQuote(String answer) {
        lastBody = answer;
        IOException thrown = assertThrows(IOException.class, this::candles);
        assertNull(thrown.getCause(), answer);
        assertFalse(thrown.getMessage().contains("\u001b"), answer);
    }

    private interface Task {
        void run() throws Exception;
    }

    private static List<String> logOf(Task task) throws Exception {
        List<String> messages = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                messages.add(MessageFormat.format(entry.getMessage(), entry.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(BybitRest.class.getName());
        logger.addHandler(handler);
        try {
            task.run();
        } finally {
            logger.removeHandler(handler);
        }
        return messages;
    }

    /** AAPLX is among the known ones here. */
    @Test
    void namesTheStocksThatAreNotKnownOnce() throws Exception {
        try (var in = getClass().getResourceAsStream("/bybit/instruments.json")) {
            lastBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertEquals(List.of("Bybit marks these as stocks, but coins.yml does not have them: HOODX"), logOf(() -> {
            rest.instruments();
            rest.instruments();
        }));
    }

    @Test
    void warnsOfFurtherPages() throws Exception {
        lastBody = list().replace("\"list\"", "\"nextPageCursor\":\"\",\"list\"");
        assertEquals(List.of(), logOf(rest::instruments));
        lastBody = list().replace("]}", "],\"nextPageCursor\":\"abc\"}");
        assertEquals(List.of("Bybit pair list: there are more pages, which are not read"), logOf(rest::instruments));
    }

    @Test
    void sendsNoMoreThanAQuarterOfTheMinuteInFiveSeconds() throws Exception {
        BybitRest small = new BybitRest(URI.create("http://localhost:" + server.getAddress().getPort()), 8,
                Set.of(), nanos::get, () -> NOW);
        lastBody = list();
        small.instruments();
        small.instruments();
        Future<?> third = threads.submit(small::instruments);
        Thread.sleep(300);
        assertEquals(2, asked.size());

        nanos.addAndGet(Duration.ofSeconds(5).toNanos());
        third.get(10, TimeUnit.SECONDS);
        small.close();
    }
}

package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BinanceRestTest {

    private final AtomicReference<String> asked = new AtomicReference<>();
    private final CountDownLatch done = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer server;
    private int status = 200;
    private String body = "{\"symbols\":[]}";
    private String retryAfter;
    /** Where the server stops answering: never, before the headers or half way through the body. */
    private Stall stall = Stall.NONE;

    private enum Stall { NONE, HEADERS, BODY }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            asked.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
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
        return new BinanceRest(address()).instruments();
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
    void givesUpOnAServerThatHangs() {
        body = symbols(symbol("DDDUSDT", "DDD", "TRADING", true));
        for (Stall where : new Stall[] {Stall.HEADERS, Stall.BODY}) {
            stall = where;
            BinanceRest rest = new BinanceRest(address(), Duration.ofSeconds(1), Duration.ofMillis(300));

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

    private static String symbols(String... symbols) {
        return "{\"symbols\":[" + String.join(",", symbols) + "]}";
    }

    private static String symbol(String symbol, String base, String status, boolean spot) {
        return "{\"symbol\":\"" + symbol + "\",\"status\":\"" + status + "\",\"baseAsset\":\"" + base
                + "\",\"quoteAsset\":\"USDT\",\"isSpotTradingAllowed\":" + spot + "}";
    }
}

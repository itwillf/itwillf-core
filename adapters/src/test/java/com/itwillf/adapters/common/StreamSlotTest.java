package com.itwillf.adapters.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.RecordingListener;
import com.itwillf.adapters.testing.RecordingListener.Connected;
import com.itwillf.adapters.testing.RecordingListener.Gapped;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What an exchange needs that has ids with gaps and pings of its own. Binance's tests cover the rest. */
class StreamSlotTest {

    private static final String A = "AAAUSDT";
    private static final Duration NEVER = Duration.ofHours(23);

    private final FakeBinance server = new FakeBinance();
    private final RecordingListener listener = new RecordingListener();
    private final TestProtocol protocol = new TestProtocol();
    private StreamingAdapter adapter;

    // For the test that needs a socket without an adapter.
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final HttpClient client = HttpClient.newBuilder().executor(workers).build();

    // Changed by the tests that need other values.
    private Duration rotateAfter;
    private Duration overlap = Duration.ofMillis(200);
    private Duration quiet = Duration.ofSeconds(1);
    private Duration keepAlive;

    @AfterEach
    void close() {
        if (adapter != null) {
            adapter.close();
        }
        client.shutdownNow();
        timers.shutdownNow();
        workers.shutdownNow();
        server.close();
    }

    private StreamSettings settings() {
        return new StreamSettings(server.settings().stream(), 400, Duration.ofMillis(200), rotateAfter, overlap,
                Duration.ofSeconds(5), quiet, Duration.ofSeconds(1), keepAlive, Duration.ofMillis(100),
                Duration.ofSeconds(1), Duration.ofMillis(20));
    }

    /** Starts, and waits until the pair is covered and the connection is up. */
    private void watch() {
        adapter = new StreamingAdapter(protocol, new OnePair(), settings());
        adapter.start(listener);
        listener.awaitCovered(A, 1);
        listener.await("connection", () -> listener.calls(Connected.class).contains(new Connected(0, true)));
    }

    private void trade(long id) {
        server.trade(A, 2.0, 3.0, Side.BUY, id);
    }

    private List<Gap> gaps() {
        return listener.calls(Gapped.class).stream().map(Gapped::gap).toList();
    }

    /** Ids without any order, all different. */
    private static List<Long> scattered(int from, int to) {
        return LongStream.range(from, to).mapToObj(i -> i * 0x9E3779B97F4A7C15L >>> 1).toList();
    }

    @Test
    void withoutConsecutiveIdsAJumpIsNoGap() {
        watch();

        trade(5);
        trade(90);
        trade(7);
        listener.awaitTrade(A, 7);

        assertEquals(List.of(5L, 90L, 7L), listener.ids(A));
        assertEquals(List.of(), gaps());
    }

    @Test
    void withoutConsecutiveIdsARepetitionIsDropped() {
        List<Long> ids = new ArrayList<>(scattered(1, 102));
        watch();

        trade(ids.getFirst());
        server.repeatLast(A);
        ids.stream().skip(1).forEach(this::trade);
        trade(ids.getFirst());
        trade(3);
        listener.awaitTrade(A, 3);

        ids.add(3L);
        assertEquals(ids, listener.ids(A));
        assertEquals(List.of(), gaps());
    }

    /**
     * More trades than the pair remembers. The new connection has them all when it takes over, or is
     * so far behind that they are still coming.
     */
    @ParameterizedTest
    @CsvSource({"0, 1000", "600, 200"})
    void withoutConsecutiveIdsAConnectionChangeRepeatsAndLosesNothing(long behindMs, long overlapMs) {
        overlap = Duration.ofMillis(overlapMs);
        List<Long> ids = scattered(1, 3_001);
        server.delay(0, behindMs);
        watch();
        trade(ids.getFirst());
        server.announceShutdown();
        FakeBinance.await("subscription", () -> server.connections() == 2 && server.isSubscribed(1, A));

        ids.stream().skip(1).limit(1_999).forEach(this::trade);
        FakeBinance.await("replacement", () -> server.isClosed(0));
        ids.stream().skip(2_000).forEach(this::trade);
        listener.awaitTrade(A, ids.getLast());

        assertEquals(ids, listener.ids(A));
        assertEquals(List.of(), gaps());
    }

    @Test
    void withoutConsecutiveIdsATradeOnBothConnectionsProvesThatNothingIsLost() {
        overlap = Duration.ofSeconds(10);
        quiet = NEVER;
        server.answerPings(false);
        watch();
        server.announceShutdown();
        FakeBinance.await("ping", () -> server.pingsOn(0) == 1);
        trade(70);
        trade(20);
        listener.awaitTrade(A, 20);
        server.awaitRead(1);

        server.cutConnection(0);
        trade(50);
        listener.awaitTrade(A, 50);

        assertEquals(List.of(70L, 20L, 50L), listener.ids(A));
        assertEquals(List.of(), gaps());
    }

    @Test
    void withoutConsecutiveIdsATradeOnTheNewConnectionAloneProvesNothing() {
        overlap = Duration.ofSeconds(10);
        quiet = NEVER;
        server.answerPings(false);
        server.delay(1_000); // What the old connection still had to deliver is lost.
        watch();
        trade(70);
        listener.awaitTrade(A, 70);
        server.announceShutdown();
        FakeBinance.await("ping", () -> server.pingsOn(0) == 1);
        trade(20);
        server.awaitRead(1);

        server.cutConnection(0);
        listener.awaitTrade(A, 20);

        assertEquals(List.of(70L, 20L), listener.ids(A));
        assertEquals(1, gaps().size());
        assertEquals(Set.of(A), gaps().getFirst().symbols());
    }

    @Test
    void keepAlivePingsABusyConnection() {
        keepAlive = Duration.ofMillis(100);
        protocol.pingsAsText = true;
        server.pingEvery(NEVER);
        watch();

        int before = protocol.pings.get();
        long end = System.nanoTime() + Duration.ofMillis(500).toNanos();
        for (long id = 1; System.nanoTime() < end; id++) {
            trade(id);
            sleep(10);
        }

        int sent = protocol.pings.get() - before;
        assertTrue(sent >= 3 && sent <= 10, sent + " pings");
        FakeBinance.await("pings", () -> server.messagesOn(0).size() > sent);
        assertEquals(0, server.pingsOn(0));
        assertEquals(1, server.connections());
    }

    @Test
    void keepAliveMayUseWebSocketPings() {
        keepAlive = Duration.ofMillis(100);
        quiet = NEVER;
        watch();

        FakeBinance.await("pings", () -> server.pingsOn(0) >= 3);
    }

    @Test
    void neverRotates() {
        watch();

        sleep(1_000);

        assertEquals(1, server.connections());
        assertEquals(List.of(new Connected(0, false), new Connected(0, true)), listener.calls(Connected.class));
    }

    @Test
    void aPongWithoutTokenAnswersTheOldestPing() {
        protocol.pingsAsText = true;
        quiet = NEVER;
        server.pingEvery(NEVER);
        server.answerRequests(false); // The pongs are sent by hand.
        Turns turns = new Turns(timers, workers);
        AtomicBoolean opened = new AtomicBoolean();
        StreamSocket socket = new StreamSocket(new Silent(opened), turns, protocol, settings());
        turns.take(() -> socket.open(client, settings().stream()));
        FakeBinance.await("connection", opened::get);

        long[] asked = new long[2];
        for (int i = 0; i < 2; i++) {
            int ping = i;
            turns.take(() -> {
                asked[ping] = System.nanoTime();
                socket.ping();
            });
        }
        FakeBinance.await("pings", () -> server.messagesOn(0).size() == 2);

        server.sendToAll("{\"pong\":true}");
        FakeBinance.await("first answer", () -> isComplete(turns, socket, asked[0]));
        assertFalse(isComplete(turns, socket, asked[1]));

        server.sendToAll("{\"pong\":true}");
        FakeBinance.await("second answer", () -> isComplete(turns, socket, asked[1]));
    }

    private static boolean isComplete(Turns turns, StreamSocket socket, long nanos) {
        AtomicBoolean complete = new AtomicBoolean();
        turns.take(() -> complete.set(socket.isCompleteUntil(nanos)));
        return complete.get();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Speaks with {@link FakeBinance}, but promises less than Binance does. */
    private static final class TestProtocol implements Protocol {
        private static final Pattern TRADE =
                Pattern.compile("\"s\":\"(\\w+)\",\"a\":(\\d+),.*\"T\":(\\d+)");
        private static final Pattern REPLY = Pattern.compile("\\{\"result\":null,\"id\":(\\d+)}");
        /** The server answers every request alike, so the id tells the pings apart. */
        private static final long FIRST_PING = 1_000_000;

        final AtomicInteger pings = new AtomicInteger();
        volatile boolean pingsAsText;

        @Override
        public String exchange() {
            return "test";
        }

        @Override
        public URI endpoint(URI stream) {
            return stream.resolve("/stream");
        }

        @Override
        public StreamMessage parse(String text) throws IOException {
            Matcher trade = TRADE.matcher(text);
            if (trade.find()) {
                return new StreamMessage.Trades(List.of(new Trade("test", trade.group(1), 2.0, 3.0, Side.BUY,
                        Long.parseLong(trade.group(3)), Long.parseLong(trade.group(2)))));
            }
            Matcher reply = REPLY.matcher(text);
            if (reply.matches()) {
                long id = Long.parseLong(reply.group(1));
                return id >= FIRST_PING ? new StreamMessage.Pong(id - FIRST_PING) : new StreamMessage.Reply(id, true);
            }
            if (text.equals("{\"pong\":true}")) {
                return new StreamMessage.Pong(StreamMessage.Pong.NO_TOKEN);
            }
            return text.contains("serverShutdown") ? new StreamMessage.Closing() : new StreamMessage.Other();
        }

        @Override
        public String subscribe(long id, List<String> symbols) {
            return request("SUBSCRIBE", id, symbols);
        }

        @Override
        public String unsubscribe(long id, List<String> symbols) {
            return request("UNSUBSCRIBE", id, symbols);
        }

        @Override
        public String ping(long token) {
            if (!pingsAsText) {
                return null;
            }
            pings.incrementAndGet();
            return request("PING", FIRST_PING + token, List.of());
        }

        private static String request(String method, long id, List<String> symbols) {
            return "{\"method\":\"" + method + "\",\"id\":" + id + ",\"params\":[" + symbols.stream()
                    .map(symbol -> "\"" + symbol.toLowerCase() + "@aggTrade\"").collect(Collectors.joining(","))
                    + "]}";
        }

        @Override
        public int pairsPerRequest() {
            return 10;
        }

        @Override
        public boolean consecutiveIds() {
            return false;
        }
    }

    private static final class OnePair implements MarketRest {
        @Override
        public List<Instrument> instruments() {
            return List.of(new Instrument("test", A, "AAA", "USDT"));
        }

        @Override
        public Candles candles(Instrument pair, long fromMs, long toMs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OptionalLong firstTradedMs(Instrument pair) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    /** An owner that only wants to know when the socket is open. */
    private record Silent(AtomicBoolean open) implements StreamSocket.Owner {
        @Override
        public void opened(StreamSocket socket) {
            open.set(true);
        }

        @Override
        public void answered(StreamSocket socket, List<String> symbols, boolean accepted) {
        }

        @Override
        public void traded(StreamSocket socket, StreamSocket.Subscription subscription, List<Trade> trades,
                long receivedMs) {
        }

        @Override
        public void alive(StreamSocket socket, long receivedMs) {
        }

        @Override
        public void unreadable(StreamSocket socket, String text, IOException why) {
        }

        @Override
        public void leaving(StreamSocket socket) {
        }

        @Override
        public void failed(StreamSocket socket, String why) {
        }
    }
}

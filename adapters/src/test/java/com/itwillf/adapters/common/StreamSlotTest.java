package com.itwillf.adapters.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.RecordingListener;
import com.itwillf.adapters.testing.RecordingListener.Connected;
import com.itwillf.adapters.testing.RecordingListener.Covered;
import com.itwillf.adapters.testing.RecordingListener.Gapped;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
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
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What an exchange needs that has ids with gaps and pings of its own. Binance's tests cover the rest. */
class StreamSlotTest {

    private static final String A = "AAAUSDT";
    private static final String B = "BBBUSDT";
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
    private List<String> listed = List.of(A, B);
    private Duration rotateAfter;
    private Duration overlap = Duration.ofMillis(200);
    private Duration quiet = Duration.ofSeconds(1);
    private Duration keepAlive;
    private Duration messageInterval = Duration.ofMillis(20);
    /** Also how long a pair must be readable before it is covered again. */
    private Duration backoffMax = Duration.ofSeconds(1);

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
                backoffMax, messageInterval);
    }

    /** Starts, and waits until the pairs are covered and the connection is up. */
    private void watch() {
        adapter = new StreamingAdapter(protocol, new Pairs(listed), settings());
        adapter.start(listener);
        listed.forEach(symbol -> listener.awaitCovered(symbol, 1));
        listener.await("connection", () -> listener.calls(Connected.class).contains(new Connected(0, true)));
    }

    private void trade(long id) {
        server.trade(A, 2.0, 3.0, Side.BUY, id);
    }

    /** A message with trades of A, made now. Their time must not depend on when a connection reads them. */
    private static String several(String ids) {
        return "several " + A + " " + System.currentTimeMillis() + " " + ids;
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
        listed = List.of(A);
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
        listed = List.of(A);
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

        server.sendPong(ByteBuffer.allocate(Long.BYTES).putLong(StreamMessage.Pong.NO_TOKEN).flip());
        server.awaitRead(0);
        assertFalse(isComplete(turns, socket, asked[0]));

        server.sendToAll("{\"pong\":true}");
        FakeBinance.await("first answer", () -> isComplete(turns, socket, asked[0]));
        assertFalse(isComplete(turns, socket, asked[1]));

        server.sendToAll("{\"pong\":true}");
        FakeBinance.await("second answer", () -> isComplete(turns, socket, asked[1]));
    }

    @Test
    void aPongWithoutTokenAnswersNoPingThatWasNotSent() {
        protocol.pingsAsText = true;
        messageInterval = Duration.ofSeconds(1);
        quiet = NEVER;
        server.pingEvery(NEVER);
        server.answerRequests(false);
        Turns turns = new Turns(timers, workers);
        AtomicBoolean opened = new AtomicBoolean();
        StreamSocket socket = new StreamSocket(new Silent(opened), turns, protocol, settings());
        turns.take(() -> socket.open(client, settings().stream()));
        FakeBinance.await("connection", opened::get);
        long[] asked = new long[1];
        turns.take(() -> {
            socket.subscribe(List.of(A)); // The ping has to wait for a second after this.
            asked[0] = System.nanoTime();
            socket.ping();
        });

        server.sendToAll("{\"pong\":true}");
        server.awaitRead(0);
        assertFalse(isComplete(turns, socket, asked[0]));

        FakeBinance.await("ping", () -> protocol.pings.get() == 1);
        server.sendToAll("{\"pong\":true}");
        FakeBinance.await("answer", () -> isComplete(turns, socket, asked[0]));
    }

    private int coveredTimes(String symbol) {
        return (int) listener.calls(Covered.class).stream()
                .filter(covered -> covered.pairs().stream().anyMatch(pair -> pair.symbol().equals(symbol))).count();
    }

    private static Set<String> affected(String named) {
        return named.isEmpty() ? Set.of(A, B) : Set.of(named);
    }

    @ParameterizedTest
    @ValueSource(strings = {A, ""})
    void withoutConsecutiveIdsAnUnreadableMessageIsAGap(String named) {
        watch();
        trade(5);
        listener.awaitTrade(A, 5);
        long before = System.currentTimeMillis();

        server.sendToAll("unreadable " + named);
        listener.awaitCovered(A, 2);
        trade(90);
        listener.awaitTrade(A, 90);

        assertEquals(1, gaps().size());
        assertEquals(affected(named), gaps().getFirst().symbols());
        assertEquals(Gap.OPEN, gaps().getFirst().toMs());
        assertEquals(named.isEmpty() ? 2 : 1, coveredTimes(B));
        assertTrue(listener.calls(Covered.class).getLast().fromMs() >= before);
        assertEquals(1, server.connections());
    }

    @Test
    void aPairThatIsAlwaysUnreadableStaysInOneGapUntilItRecovers() {
        watch();

        for (int i = 0; i < 150; i++) { // Longer than the second after which it may recover.
            server.sendToAll("unreadable " + A);
            server.trade(B, 2.0, 3.0, Side.BUY, i + 1);
            sleep(10);
        }
        listener.awaitTrade(B, 150);
        assertEquals(2, gaps().size());
        assertEquals(2, coveredTimes(A));
        long last = System.currentTimeMillis();

        listener.awaitCovered(A, 3);
        long tookMs = System.currentTimeMillis() - last;
        assertTrue(tookMs >= 800, "covered after " + tookMs + " ms");
        assertEquals(2, gaps().size());
        assertTrue(gaps().stream().allMatch(gap -> gap.symbols().equals(Set.of(A))));
        assertEquals(1, coveredTimes(B));
    }

    /** Two unreadable messages in a row: the pair is not covered again until it has recovered. */
    private void makeAWaitForItsRecovery() {
        server.sendToAll("unreadable " + A);
        server.sendToAll("unreadable " + A);
        listener.await("second gap", () -> gaps().size() == 2);
        assertEquals(2, coveredTimes(A));
    }

    /**
     * A cut during a pause in reading is only noticed by an unanswered ping, up to 2 s later here. As
     * in the live settings, a recovery takes longer. If it did not, the pair would rightly be covered
     * on the dead connection first, and once more on the next.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConnectionChangeCoversAPairThatWaitsForItsRecovery(boolean orderly) {
        backoffMax = Duration.ofSeconds(4);
        watch();
        makeAWaitForItsRecovery();

        if (orderly) {
            server.announceShutdown();
        } else {
            server.cutConnections();
        }
        listener.awaitCovered(A, 3);
        sleep(backoffMax.toMillis() + 500); // The time for the recovery comes and goes.
        trade(90);
        listener.awaitTrade(A, 90);

        assertEquals(2, server.connections());
        assertEquals(3, coveredTimes(A));
        assertEquals(orderly ? 1 : 2, coveredTimes(B));
        // A was in a gap already, so only a lost connection is one, and only for B.
        assertEquals(orderly ? List.of() : List.of(Set.of(B)),
                gaps().stream().skip(2).map(Gap::symbols).toList());
    }

    @Test
    void closingWhileAPairWaitsForItsRecoveryStopsEverything() {
        watch();
        makeAWaitForItsRecovery();

        adapter.close();
        int calls = listener.calls(RecordingListener.Call.class).size();
        sleep(1_500);

        assertEquals(calls, listener.calls(RecordingListener.Call.class).size());
        assertEquals(0, adapter.waitingTimers());
    }

    /** The old connection dies, and has shown before that it had all until the new one was ready. */
    @ParameterizedTest
    @ValueSource(strings = {A, ""})
    void anUnreadableMessageOnTheNextConnectionTakesItsProofAway(String named) {
        overlap = Duration.ofSeconds(10);
        quiet = NEVER;
        watch();
        server.announceShutdown();
        FakeBinance.await("ping", () -> server.pingsOn(0) == 1);
        trade(70);
        server.trade(B, 2.0, 3.0, Side.BUY, 70);
        listener.awaitTrade(A, 70);
        listener.awaitTrade(B, 70);
        server.awaitRead(0);
        server.awaitRead(1);
        server.sendTo(1, "unreadable " + named);
        server.awaitRead(1);

        server.cutConnection(0);
        listener.awaitCovered(A, 2);
        trade(90);
        listener.awaitTrade(A, 90);

        assertEquals(1, gaps().size());
        assertEquals(affected(named), gaps().getFirst().symbols());
        assertEquals(List.of(70L, 90L), listener.ids(A));
    }

    @Test
    void aTradeOnBothConnectionsAfterTheUnreadableMessageIsProofAgain() {
        overlap = Duration.ofSeconds(10);
        quiet = NEVER;
        watch();
        server.announceShutdown();
        FakeBinance.await("ping", () -> server.pingsOn(0) == 1);
        server.sendTo(1, "unreadable " + A);
        server.awaitRead(1);
        trade(70);
        listener.awaitTrade(A, 70);
        server.awaitRead(1);

        server.cutConnection(0);
        trade(90);
        listener.awaitTrade(A, 90);

        assertEquals(List.of(), gaps());
        assertEquals(List.of(70L, 90L), listener.ids(A));
    }

    /** The new connection has a trade that the old one could not read, and then many that it could. */
    @Test
    void aTradeThatOnlyTheNextConnectionCouldReadDoesNotLetRepetitionsThrough() {
        overlap = Duration.ofSeconds(1);
        List<Long> ids = scattered(1, 1_001);
        watch();
        server.announceShutdown();
        FakeBinance.await("subscription", () -> server.connections() == 2 && server.isSubscribed(1, A));
        server.sendTo(0, "unreadable " + A);
        server.sendTo(1, several("7"));
        ids.forEach(this::trade);

        FakeBinance.await("replacement", () -> server.isClosed(0));
        trade(3);
        listener.awaitTrade(A, 3);

        List<Long> expected = new ArrayList<>(ids);
        expected.addAll(List.of(7L, 3L));
        assertEquals(expected, listener.ids(A));
    }

    @Test
    void repetitionsAmongTheTradesOfOneMessageAreDropped() {
        overlap = Duration.ofSeconds(1);
        watch();
        server.sendToAll(several("50,20,70"));
        server.sendToAll(several("20,90,70,90,10"));
        listener.awaitTrade(A, 10);
        assertEquals(List.of(50L, 20L, 70L, 90L, 10L), listener.ids(A));

        server.announceShutdown();
        FakeBinance.await("subscription", () -> server.connections() == 2 && server.isSubscribed(1, A));
        server.sendToAll(several("10,40,30"));
        server.sendTo(1, several("40,30,60,60,80"));
        FakeBinance.await("replacement", () -> server.isClosed(0));
        trade(3);
        listener.awaitTrade(A, 3);

        assertEquals(List.of(50L, 20L, 70L, 90L, 10L, 40L, 30L, 60L, 80L, 3L), listener.ids(A));
        assertEquals(List.of(), gaps());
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
        private static final Pattern SEVERAL = Pattern.compile("several (\\w+) (\\d+) (.+)");
        private static final Pattern UNREADABLE = Pattern.compile("unreadable (\\w*)");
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
            Matcher several = SEVERAL.matcher(text);
            if (several.matches()) {
                return new StreamMessage.Trades(Stream.of(several.group(3).split(","))
                        .map(id -> new Trade("test", several.group(1), 2.0, 3.0, Side.BUY,
                                Long.parseLong(several.group(2)), Long.parseLong(id))).toList());
            }
            Matcher unreadable = UNREADABLE.matcher(text);
            if (unreadable.matches()) {
                throw unreadable.group(1).isEmpty() ? new IOException("expected by the test")
                        : new UnreadableMessageException("expected by the test", unreadable.group(1), null);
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

    private record Pairs(List<String> symbols) implements MarketRest {
        @Override
        public List<Instrument> instruments() {
            return symbols.stream()
                    .map(symbol -> new Instrument("test", symbol, symbol.replace("USDT", ""), "USDT")).toList();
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
        public void missed(StreamSocket socket, List<String> symbols, long beforeMs) {
        }

        @Override
        public void leaving(StreamSocket socket) {
        }

        @Override
        public void failed(StreamSocket socket, String why) {
        }
    }
}

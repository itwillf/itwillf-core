package com.itwillf.adapters.testing;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Fields;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;
import tools.jackson.core.io.JsonStringEncoder;

/**
 * What the local servers of all exchanges share: a pair list, candles of the trades sent, and trade
 * streams, with failures on demand. The subclass says how its exchange writes them, and calls
 * {@link #start} at the end of its constructor.
 */
public abstract class LocalServer implements FakeExchange {

    private static final Duration PATIENCE = Duration.ofSeconds(20);
    private static final Connection[] NOBODY = {};

    private final Server server = new Server();
    private final ServerConnector connector = new ServerConnector(server);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "fake-exchange-timer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile byte[] pairList;
    private final Queue<ListFailure> listFailures = new ConcurrentLinkedQueue<>();
    private final List<Long> listRequests = new CopyOnWriteArrayList<>();

    /** One-minute candles of the trades sent, by symbol and start. */
    private final Map<String, NavigableMap<Long, Candle>> candles = new ConcurrentHashMap<>();
    private final AtomicInteger candleRequests = new AtomicInteger();
    private volatile boolean holdingCandles;
    private volatile boolean recording = true;
    private volatile Past past = (symbol, startMs) -> null;
    private volatile long pastFromMs = Long.MAX_VALUE;

    /** Every connection since the start. */
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final List<Long> attempts = new CopyOnWriteArrayList<>();
    private final Map<String, Connection[]> receivers = new ConcurrentHashMap<>();
    private final Map<String, String> lastTrades = new ConcurrentHashMap<>();
    private final Set<String> refusedTopics = ConcurrentHashMap.newKeySet();
    private volatile boolean keepingGoodTopics;
    private volatile boolean refusingConnections;
    private volatile boolean answering = true;
    private volatile boolean answeringPings = true;
    private volatile Duration pingInterval = Duration.ofMillis(200);
    private volatile long[] delaysMs = {};

    /** Candles of the time before any trade was sent. */
    public interface Past {

        /** Null if the pair did not trade in this minute. */
        Bar minute(String symbol, long startMs);
    }

    private record ListFailure(int status, String retryAfter) {}

    protected record Candle(Bar bar, double volume, double buyQuantity) {
        Candle then(Candle later) {
            return new Candle(bar.then(later.bar), volume + later.volume, buyQuantity + later.buyQuantity);
        }
    }

    /** What an adapter asks for with a message. */
    protected enum Kind { SUBSCRIBE, UNSUBSCRIBE, PING }

    /** A message from an adapter. {@code id} is as it was written, and {@code topics} is empty for a ping. */
    protected record Asked(Kind kind, String id, List<String> topics) {}

    /** With a null host, on this port of every network interface. Port 0 is a free one. */
    protected LocalServer(String host, int port, String streamPath) {
        connector.setHost(host);
        connector.setPort(port);
        server.addConnector(connector);
        WebSocketUpgradeHandler streams = WebSocketUpgradeHandler.from(server, container -> {
            container.setIdleTimeout(Duration.ZERO);
            container.addMapping(streamPath, (request, response, callback) -> new Connection());
        });
        streams.setHandler(new Handler.Abstract() {
            @Override
            public boolean handle(Request request, Response response, org.eclipse.jetty.util.Callback callback)
                    throws Exception {
                return serveList(request, response, callback) || serveCandles(request, response, callback);
            }
        });
        server.setHandler(new Handler.Wrapper(streams) {
            @Override
            public boolean handle(Request request, Response response, org.eclipse.jetty.util.Callback callback)
                    throws Exception {
                if (Request.getPathInContext(request).equals(streamPath)) {
                    attempts.add(System.nanoTime());
                    if (refusingConnections) {
                        Response.writeError(request, response, callback, 503);
                        return true;
                    }
                }
                return super.handle(request, response, callback);
            }
        });
    }

    protected final void start() {
        pairList = pairList();
        try {
            server.start();
        } catch (Exception e) {
            throw new IllegalStateException("The fake exchange did not start", e);
        }
    }

    public final int port() {
        return connector.getLocalPort();
    }

    // How the exchange writes things

    protected abstract String pairListPath();

    protected abstract byte[] pairList(Instrument... pairs);

    protected abstract String candlesPath();

    /** The answer to a request for candles. */
    protected abstract String candles(Fields query);

    /** What a connection subscribes to for the trades of a pair. */
    protected abstract String topic(String symbol);

    /** A message with one trade. */
    protected abstract String tradeMessage(String symbol, String price, String quantity, Side takerSide,
            long id, long timeMs);

    protected abstract Asked read(String text);

    protected abstract String answer(Asked asked, boolean accepted);

    /** The refusal of a request for a topic that the connection has. */
    protected String answerAlready(Asked asked) {
        return answer(asked, false);
    }

    /** Whether the exchange would refuse this, whatever the test wants. */
    protected boolean isImpossible(Asked asked) {
        return false;
    }

    // The pair list

    @Override
    public final void list(Instrument... pairs) {
        pairList = pairList(pairs);
    }

    /** Answers one request for the pair list with this status. {@code retryAfter} may be null. */
    public final void failNextList(int status, String retryAfter) {
        listFailures.add(new ListFailure(status, retryAfter));
    }

    /** When the pair list was asked for, on the clock of {@link System#nanoTime}. */
    public final List<Long> listRequests() {
        return List.copyOf(listRequests);
    }

    private boolean serveList(Request request, Response response, org.eclipse.jetty.util.Callback callback) {
        if (!Request.getPathInContext(request).equals(pairListPath())) {
            return false;
        }
        listRequests.add(System.nanoTime());
        ListFailure failure = listFailures.poll();
        if (failure != null) {
            response.setStatus(failure.status);
            if (failure.retryAfter != null) {
                response.getHeaders().put("Retry-After", failure.retryAfter);
            }
            callback.succeeded();
        } else {
            response.getHeaders().put("Content-Type", "application/json;charset=UTF-8");
            response.write(true, ByteBuffer.wrap(pairList), callback);
        }
        return true;
    }

    // Candles

    @Override
    public final void holdCandles() {
        holdingCandles = true;
    }

    @Override
    public final void awaitCandleRequest() {
        await("request for candles", () -> candleRequests.get() > 0);
    }

    /** How many requests for candles came, those of {@code firstTradedMs} included. */
    public final int candleRequests() {
        return candleRequests.get();
    }

    /**
     * Serves these candles from {@code fromMs} on, except for minutes in which trades were sent.
     * They are worked out for each request, so they should cost little.
     */
    public final void past(long fromMs, Past candles) {
        past = candles;
        pastFromMs = Math.ceilDiv(fromMs, 60_000) * 60_000L;
    }

    /** Whether trades become candles. That costs CPU with thousands of trades a second. */
    public final void recordCandles(boolean record) {
        recording = record;
    }

    /** By start, in order. */
    protected final Map<Long, Candle> candles(String symbol, long from, long to, int limit) {
        NavigableMap<Long, Candle> sent = candles.getOrDefault(symbol, new ConcurrentSkipListMap<>());
        long pastUntil = Math.min(to, System.currentTimeMillis());
        Map<Long, Candle> found = new TreeMap<>();
        for (long start = Math.max(Math.ceilDiv(from, 60_000) * 60_000L, pastFromMs);
                start <= pastUntil && found.size() < limit; start += 60_000) {
            Bar bar = past.minute(symbol, start);
            if (bar != null && bar.trades() > 0) {
                found.put(start, new Candle(bar, (bar.buyVolume() + bar.sellVolume()) / bar.close(),
                        bar.buyVolume() / bar.close()));
            }
        }
        found.putAll(sent.subMap(from, true, to, true));
        return found;
    }

    private boolean serveCandles(Request request, Response response, org.eclipse.jetty.util.Callback callback)
            throws Exception {
        if (!Request.getPathInContext(request).equals(candlesPath())) {
            return false;
        }
        candleRequests.incrementAndGet();
        if (holdingCandles) {
            return true; // The callback is never completed.
        }
        String json = candles(Request.extractQueryParameters(request));
        response.getHeaders().put("Content-Type", "application/json;charset=UTF-8");
        response.write(true, ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8)), callback);
        return true;
    }

    private void record(String symbol, String price, String quantity, Side takerSide, long timeMs) {
        double at = Double.parseDouble(price);
        double amount = Double.parseDouble(quantity);
        boolean buy = takerSide == Side.BUY;
        Bar bar = new Bar(at, at, at, at, buy ? at * amount : 0.0, buy ? 0.0 : at * amount, 1);
        candles.computeIfAbsent(symbol, s -> new ConcurrentSkipListMap<>())
                .merge(timeMs / 60_000 * 60_000, new Candle(bar, amount, buy ? amount : 0.0), Candle::then);
    }

    protected static String quoted(String text) {
        return "\"" + new String(JsonStringEncoder.getInstance().quoteAsCharArray(text)) + "\"";
    }

    // Trades

    @Override
    public final void trade(String symbol, double price, double quantity, Side takerSide, long id) {
        trade(symbol, String.valueOf(price), String.valueOf(quantity), takerSide, id);
    }

    /** Price and quantity are sent as given; the real ones have 8 decimals. */
    public final void trade(String symbol, String price, String quantity, Side takerSide, long id) {
        long now = System.currentTimeMillis();
        String text = tradeMessage(symbol, price, quantity, takerSide, id, now);
        lastTrades.put(symbol, text);
        if (recording) {
            record(symbol, price, quantity, takerSide, now);
        }
        send(symbol, text);
    }

    @Override
    public final void repeatLast(String symbol) {
        send(symbol, lastTrades.get(symbol));
    }

    private void send(String symbol, String text) {
        for (Connection connection : receivers.getOrDefault(topic(symbol), NOBODY)) {
            connection.send(text);
        }
    }

    /** Sends this text on every present connection. */
    public final void sendToAll(String text) {
        connections.forEach(connection -> connection.send(text));
    }

    /** Sends this text only on the connection opened as number {@code index}, counted from 0. */
    public final void sendTo(int index, String text) {
        connections.get(index).send(text);
    }

    /** Sends a pong that nobody asked for on every present connection. */
    public final void sendPong(ByteBuffer payload) {
        connections.forEach(connection -> connection.session.sendPong(payload.duplicate(), Callback.NOOP));
    }

    // Connections

    @Override
    public final void awaitSubscribed(String symbol) {
        await("subscription to " + symbol, () -> connections.stream()
                .anyMatch(connection -> connection.works() && connection.answered.contains(topic(symbol))));
    }

    /** Waits until this many connections were ever opened. */
    public final void awaitConnections(int count) {
        await(count + " connections", () -> connections.size() >= count);
    }

    public static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                throw new AssertionError("no " + what + " in " + PATIENCE);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Override
    public final void cutConnections() {
        connections.forEach(connection -> connection.session.disconnect());
    }

    /** Cuts the connection opened as number {@code index}, counted from 0. */
    public final void cutConnection(int index) {
        connections.get(index).session.disconnect();
    }

    @Override
    public final void goSilent() {
        connections.forEach(connection -> connection.silent = true);
    }

    /** Answers new connections with an error, or accepts them again. */
    public final void refuseConnections(boolean refuse) {
        refusingConnections = refuse;
    }

    /** Refuses every request that names this pair, or accepts it again. */
    public final void refusePair(String symbol, boolean refuse) {
        if (refuse) {
            refusedTopics.add(topic(symbol));
        } else {
            refusedTopics.remove(topic(symbol));
        }
    }

    /**
     * Whether a refused request takes effect for the topics that are not to blame. A request for a
     * topic that the connection has is then refused too.
     */
    public final void keepGoodTopics(boolean keep) {
        keepingGoodTopics = keep;
    }

    /** Whether requests are answered. They take effect in any case. */
    public final void answerRequests(boolean answer) {
        answering = answer;
        if (answer) {
            connections.forEach(Connection::answerWaiting);
        }
    }

    /** Whether pings are answered. */
    public final void answerPings(boolean answer) {
        answeringPings = answer;
    }

    /** How often new connections are pinged. */
    public final void pingEvery(Duration interval) {
        pingInterval = interval;
    }

    /** How far each connection runs behind, in the order in which they open. The rest does not. */
    public final void delay(long... ms) {
        delaysMs = ms;
    }

    /** When a connection was asked for, refused or not, on the clock of {@link System#nanoTime}. */
    public final List<Long> attempts() {
        return List.copyOf(attempts);
    }

    /** How many connections were ever opened. */
    public final int connections() {
        return connections.size();
    }

    public final boolean isClosed(int index) {
        return connections.get(index).closed;
    }

    /** Whether this connection was told that it is subscribed to the pair. */
    public final boolean isSubscribed(int index, String symbol) {
        return connections.get(index).answered.contains(topic(symbol));
    }

    /** When each message arrived on a connection, pings and pongs included, by {@link System#nanoTime}. */
    public final List<Long> messagesOn(int index) {
        return List.copyOf(connections.get(index).receivedNanos);
    }

    /** How many pings arrived on a connection. The answers to our own do not count. */
    public final int pingsOn(int index) {
        return connections.get(index).pings.get();
    }

    /** Waits until the adapter has read everything that was sent on a connection before this call. */
    public final void awaitRead(int index) {
        Connection connection = connections.get(index);
        // A ping is answered when it is read, and messages are read in order.
        ByteBuffer token = ByteBuffer.allocate(Long.BYTES).putLong(System.nanoTime()).flip();
        connection.session.sendPing(token.duplicate(), Callback.NOOP);
        await("answer to a ping", () -> connection.pongs.contains(token));
    }

    @Override
    public final void close() {
        timer.shutdownNow();
        try {
            server.stop();
        } catch (Exception e) {
            throw new IllegalStateException("The fake exchange did not stop", e);
        }
    }

    /** One WebSocket. Public because Jetty calls it. */
    public final class Connection implements Session.Listener.AutoDemanding {

        private final Set<String> answered = ConcurrentHashMap.newKeySet();
        private final Queue<Runnable> waitingAnswers = new ConcurrentLinkedQueue<>();
        private final List<Long> receivedNanos = new CopyOnWriteArrayList<>();
        private final AtomicInteger pings = new AtomicInteger();
        private final Set<ByteBuffer> pongs = ConcurrentHashMap.newKeySet();
        private volatile Session session;
        private volatile boolean silent;
        private volatile boolean closed;
        private volatile long delayMs;

        private boolean works() {
            return !silent && !closed;
        }

        private void send(String text) {
            deliver(() -> session.sendText(text, Callback.NOOP));
        }

        private void deliver(Runnable message) {
            if (!works()) {
                return;
            }
            if (delayMs == 0) {
                message.run();
            } else {
                timer.schedule(message, delayMs, TimeUnit.MILLISECONDS);
            }
        }

        @Override
        public void onWebSocketOpen(Session opened) {
            session = opened;
            synchronized (connections) {
                int index = connections.size();
                delayMs = index < delaysMs.length ? delaysMs[index] : 0;
                connections.add(this);
            }
            long pingNanos = pingInterval.toNanos();
            timer.scheduleAtFixedRate(() -> deliver(() -> session.sendPing(ByteBuffer.allocate(0), Callback.NOOP)),
                    pingNanos, pingNanos, TimeUnit.NANOSECONDS);
        }

        @Override
        public void onWebSocketText(String text) {
            receivedNanos.add(System.nanoTime());
            Asked asked = read(text);
            if (asked.kind() == Kind.PING) {
                pings.incrementAndGet();
                if (answeringPings) {
                    send(answer(asked, true));
                }
            } else {
                request(asked);
            }
        }

        private void request(Asked asked) {
            boolean subscribe = asked.kind() == Kind.SUBSCRIBE;
            boolean already = keepingGoodTopics && subscribe && asked.topics().stream().anyMatch(this::has);
            boolean refused = already || isImpossible(asked)
                    || asked.topics().stream().anyMatch(refusedTopics::contains);
            for (String topic : asked.topics()) {
                if (!refused || keepingGoodTopics && !refusedTopics.contains(topic) && !has(topic)) {
                    if (subscribe) {
                        receivers.merge(topic, new Connection[] {this}, LocalServer::join);
                    } else {
                        remove(topic);
                    }
                }
            }
            String text = already ? answerAlready(asked) : answer(asked, !refused);
            waitingAnswers.add(() -> {
                send(text);
                if (subscribe && !refused) {
                    answered.addAll(asked.topics());
                }
            });
            if (answering) {
                answerWaiting();
            }
        }

        private boolean has(String topic) {
            return List.of(receivers.getOrDefault(topic, NOBODY)).contains(this);
        }

        private void answerWaiting() {
            for (Runnable answer = waitingAnswers.poll(); answer != null; answer = waitingAnswers.poll()) {
                answer.run();
            }
        }

        private void remove(String topic) {
            answered.remove(topic);
            receivers.computeIfPresent(topic, (s, all) -> {
                List<Connection> left = new ArrayList<>(List.of(all));
                left.remove(this);
                return left.isEmpty() ? null : left.toArray(NOBODY);
            });
        }

        @Override
        public void onWebSocketPing(ByteBuffer payload) {
            receivedNanos.add(System.nanoTime());
            pings.incrementAndGet();
            if (!answeringPings) {
                return;
            }
            ByteBuffer copy = ByteBuffer.allocate(payload.remaining()).put(payload).flip();
            deliver(() -> session.sendPong(copy, Callback.NOOP));
        }

        @Override
        public void onWebSocketPong(ByteBuffer payload) {
            receivedNanos.add(System.nanoTime());
            pongs.add(ByteBuffer.allocate(payload.remaining()).put(payload).flip());
        }

        @Override
        public void onWebSocketError(Throwable cause) {
            // A connection that broke off. Jetty reports the close as well.
        }

        @Override
        public void onWebSocketClose(int status, String reason, Callback callback) {
            closed = true;
            receivers.keySet().forEach(this::remove);
            callback.succeed();
        }
    }

    private static Connection[] join(Connection[] some, Connection[] more) {
        List<Connection> all = new ArrayList<>(List.of(some));
        all.addAll(List.of(more));
        return all.toArray(NOBODY);
    }
}

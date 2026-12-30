package com.itwillf.adapters.testing;

import com.itwillf.adapters.binance.BinanceAdapter;
import com.itwillf.adapters.binance.BinanceSettings;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.core.json.JsonFactory;

/** The pair list, the candles and the trade streams of Binance, with failures on demand. */
public final class FakeBinance implements FakeExchange {

    private static final JsonFactory JSON = new JsonFactory();
    private static final Duration PATIENCE = Duration.ofSeconds(20);
    private static final Connection[] NOBODY = {};

    private final Server server = new Server();
    private final ServerConnector connector = new ServerConnector(server);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "fake-exchange-timer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile byte[] pairList = pairList();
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
    private final Map<String, String> tradePrefixes = new ConcurrentHashMap<>();
    private final Map<String, String> lastTrades = new ConcurrentHashMap<>();
    private final Set<String> refusedStreams = ConcurrentHashMap.newKeySet();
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

    private record Candle(Bar bar, double volume, double buyQuantity) {
        Candle then(Candle later) {
            return new Candle(bar.then(later.bar), volume + later.volume, buyQuantity + later.buyQuantity);
        }
    }

    /** On a free port that only this machine can reach. */
    public FakeBinance() {
        this("localhost", 0);
    }

    /** On this port of every network interface. */
    public FakeBinance(int port) {
        this(null, port);
    }

    private FakeBinance(String host, int port) {
        connector.setHost(host);
        connector.setPort(port);
        server.addConnector(connector);
        WebSocketUpgradeHandler streams = WebSocketUpgradeHandler.from(server, container -> {
            container.setIdleTimeout(Duration.ZERO);
            container.addMapping("/stream", (request, response, callback) -> new Connection());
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
                if (Request.getPathInContext(request).equals("/stream")) {
                    attempts.add(System.nanoTime());
                    if (refusingConnections) {
                        Response.writeError(request, response, callback, 503);
                        return true;
                    }
                }
                return super.handle(request, response, callback);
            }
        });
        try {
            server.start();
        } catch (Exception e) {
            throw new IllegalStateException("The fake exchange did not start", e);
        }
    }

    public int port() {
        return connector.getLocalPort();
    }

    /** For this server, with short timings. */
    public BinanceSettings settings() {
        return new BinanceSettings(URI.create("http://localhost:" + port()),
                URI.create("ws://localhost:" + port()), 400, Duration.ofMillis(200), Duration.ofHours(23),
                Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofMillis(20),
                // The pair list is read so often here that Binance's limit would stop it.
                1_000_000);
    }

    @Override
    public ExchangeAdapter adapter() {
        return new BinanceAdapter(settings());
    }

    // The pair list

    @Override
    public void list(Instrument... pairs) {
        pairList = pairList(pairs);
    }

    /** Answers one request for the pair list with this status. {@code retryAfter} may be null. */
    public void failNextList(int status, String retryAfter) {
        listFailures.add(new ListFailure(status, retryAfter));
    }

    /** When the pair list was asked for, on the clock of {@link System#nanoTime}. */
    public List<Long> listRequests() {
        return List.copyOf(listRequests);
    }

    private boolean serveList(Request request, Response response, org.eclipse.jetty.util.Callback callback) {
        if (!Request.getPathInContext(request).equals("/api/v3/exchangeInfo")) {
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
    public void holdCandles() {
        holdingCandles = true;
    }

    @Override
    public void awaitCandleRequest() {
        await("request for candles", () -> candleRequests.get() > 0);
    }

    /** How many requests for candles came, those of {@code firstTradedMs} included. */
    public int candleRequests() {
        return candleRequests.get();
    }

    /**
     * Serves these candles from {@code fromMs} on, except for minutes in which trades were sent.
     * They are worked out for each request, so they should cost little.
     */
    public void past(long fromMs, Past candles) {
        past = candles;
        pastFromMs = Math.ceilDiv(fromMs, 60_000) * 60_000L;
    }

    /** Whether trades become candles. That costs CPU with thousands of trades a second. */
    public void recordCandles(boolean record) {
        recording = record;
    }

    /** By start, in order. */
    private Map<Long, Candle> candles(String symbol, long from, long to, int limit) {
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
        if (!Request.getPathInContext(request).equals("/api/v3/klines")) {
            return false;
        }
        candleRequests.incrementAndGet();
        if (holdingCandles) {
            return true; // The callback is never completed.
        }
        Fields query = Request.extractQueryParameters(request);
        long from = Long.parseLong(query.getValue("startTime"));
        String endTime = query.getValue("endTime");
        long to = endTime == null ? Long.MAX_VALUE : Long.parseLong(endTime);
        StringBuilder json = new StringBuilder("[");
        int limit = Integer.parseInt(query.getValue("limit"));
        candles(query.getValue("symbol"), from, to, limit).entrySet().stream()
                .limit(limit)
                .forEach(entry -> appendKline(json.append(json.length() == 1 ? "" : ","),
                        entry.getKey(), entry.getValue()));
        response.getHeaders().put("Content-Type", "application/json;charset=UTF-8");
        response.write(true, ByteBuffer.wrap(json.append(']').toString().getBytes(StandardCharsets.UTF_8)),
                callback);
        return true;
    }

    private static void appendKline(StringBuilder json, long start, Candle candle) {
        Bar bar = candle.bar();
        json.append('[').append(start)
                .append(",\"").append(bar.open()).append("\",\"").append(bar.high())
                .append("\",\"").append(bar.low()).append("\",\"").append(bar.close())
                .append("\",\"").append(candle.volume()).append("\",").append(start + 59_999)
                .append(",\"").append(bar.buyVolume() + bar.sellVolume()).append("\",").append(bar.trades())
                .append(",\"").append(candle.buyQuantity()).append("\",\"").append(bar.buyVolume())
                .append("\",\"0\"]");
    }

    private void record(String symbol, String price, String quantity, Side takerSide, long timeMs) {
        double at = Double.parseDouble(price);
        double amount = Double.parseDouble(quantity);
        boolean buy = takerSide == Side.BUY;
        Bar bar = new Bar(at, at, at, at, buy ? at * amount : 0.0, buy ? 0.0 : at * amount, 1);
        candles.computeIfAbsent(symbol, s -> new ConcurrentSkipListMap<>())
                .merge(timeMs / 60_000 * 60_000, new Candle(bar, amount, buy ? amount : 0.0), Candle::then);
    }

    /** Entries as long as the real ones, about 1.5 KB each. */
    private static byte[] pairList(Instrument... pairs) {
        StringBuilder json = new StringBuilder("{\"timezone\":\"UTC\",\"serverTime\":1766700000000,"
                + "\"rateLimits\":[],\"exchangeFilters\":[],\"symbols\":[");
        for (int i = 0; i < pairs.length; i++) {
            json.append(i == 0 ? "" : ",")
                    .append("{\"symbol\":").append(quoted(pairs[i].symbol()))
                    .append(",\"status\":\"TRADING\",\"baseAsset\":").append(quoted(pairs[i].base()))
                    .append(",\"baseAssetPrecision\":8,\"quoteAsset\":").append(quoted(pairs[i].quote()))
                    .append("""
                    ,"quotePrecision":8,"quoteAssetPrecision":8,"baseCommissionPrecision":8,\
                    "quoteCommissionPrecision":8,"orderTypes":["LIMIT","LIMIT_MAKER","MARKET","STOP_LOSS",\
                    "STOP_LOSS_LIMIT","TAKE_PROFIT","TAKE_PROFIT_LIMIT"],"icebergAllowed":true,"ocoAllowed":true,\
                    "otoAllowed":true,"opoAllowed":true,"quoteOrderQtyMarketAllowed":true,\
                    "allowTrailingStop":true,"cancelReplaceAllowed":true,"amendAllowed":true,\
                    "pegInstructionsAllowed":true,"isSpotTradingAllowed":true,"isMarginTradingAllowed":true,\
                    "filters":[{"filterType":"PRICE_FILTER","minPrice":"0.01000000","maxPrice":"1000000.00000000",\
                    "tickSize":"0.01000000"},{"filterType":"LOT_SIZE","minQty":"0.00001000",\
                    "maxQty":"9000.00000000","stepSize":"0.00001000"},{"filterType":"ICEBERG_PARTS","limit":100},\
                    {"filterType":"MARKET_LOT_SIZE","minQty":"0.00000000","maxQty":"71.49329482",\
                    "stepSize":"0.00000000"},{"filterType":"TRAILING_DELTA","minTrailingAboveDelta":10,\
                    "maxTrailingAboveDelta":2000,"minTrailingBelowDelta":10,"maxTrailingBelowDelta":2000},\
                    {"filterType":"PERCENT_PRICE_BY_SIDE","bidMultiplierUp":"5","bidMultiplierDown":"0.2",\
                    "askMultiplierUp":"5","askMultiplierDown":"0.2","avgPriceMins":5},{"filterType":"NOTIONAL",\
                    "minNotional":"5.00000000","applyMinToMarket":true,"maxNotional":"9000000.00000000",\
                    "applyMaxToMarket":false,"avgPriceMins":5},{"filterType":"MAX_NUM_ORDERS","maxNumOrders":200},\
                    {"filterType":"MAX_NUM_ALGO_ORDERS","maxNumAlgoOrders":5}],"permissions":[],\
                    "permissionSets":[],"defaultSelfTradePreventionMode":"EXPIRE_MAKER",\
                    "allowedSelfTradePreventionModes":["EXPIRE_TAKER","EXPIRE_MAKER","EXPIRE_BOTH","DECREMENT"]}""");
        }
        return json.append("]}").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String quoted(String text) {
        return "\"" + new String(JsonStringEncoder.getInstance().quoteAsCharArray(text)) + "\"";
    }

    // Trades

    @Override
    public void trade(String symbol, double price, double quantity, Side takerSide, long id) {
        trade(symbol, String.valueOf(price), String.valueOf(quantity), takerSide, id);
    }

    /** Price and quantity are sent as given; the real ones have 8 decimals. */
    public void trade(String symbol, String price, String quantity, Side takerSide, long id) {
        // As little work as possible, because a load test sends 20,000 of these a second. It has
        // every field of the real message, also those that nobody reads.
        long now = System.currentTimeMillis();
        String text = tradePrefixes.computeIfAbsent(symbol, FakeBinance::tradePrefix) + id
                + ",\"p\":\"" + price + "\",\"q\":\"" + quantity + "\",\"f\":" + id + ",\"l\":" + id
                + ",\"E\":" + now + ",\"T\":" + now
                + ",\"m\":" + (takerSide == Side.SELL) + ",\"M\":true}}";
        lastTrades.put(symbol, text);
        if (recording) {
            record(symbol, price, quantity, takerSide, now);
        }
        send(symbol, text);
    }

    private static String tradePrefix(String symbol) {
        return "{\"stream\":" + quoted(stream(symbol)) + ",\"data\":{\"e\":\"aggTrade\",\"s\":" + quoted(symbol)
                + ",\"a\":";
    }

    @Override
    public void repeatLast(String symbol) {
        send(symbol, lastTrades.get(symbol));
    }

    private void send(String symbol, String text) {
        for (Connection connection : receivers.getOrDefault(stream(symbol), NOBODY)) {
            connection.send(text);
        }
    }

    private static String stream(String symbol) {
        return symbol.toLowerCase(Locale.ROOT) + "@aggTrade";
    }

    /** Sends this text on every present connection. */
    public void sendToAll(String text) {
        connections.forEach(connection -> connection.send(text));
    }

    /** Sends this text only on the connection opened as number {@code index}, counted from 0. */
    public void sendTo(int index, String text) {
        connections.get(index).send(text);
    }

    /** Sends a pong that nobody asked for on every present connection. */
    public void sendPong(ByteBuffer payload) {
        connections.forEach(connection -> connection.session.sendPong(payload.duplicate(), Callback.NOOP));
    }

    public void announceShutdown() {
        connections.forEach(Connection::announceShutdown);
    }

    /** Only on the connection opened as number {@code index}, counted from 0. */
    public void announceShutdown(int index) {
        connections.get(index).announceShutdown();
    }

    // Connections

    @Override
    public void awaitSubscribed(String symbol) {
        await("subscription to " + symbol, () -> connections.stream()
                .anyMatch(connection -> connection.works() && connection.answered.contains(stream(symbol))));
    }

    /** Waits until this many connections were ever opened. */
    public void awaitConnections(int count) {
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
    public void cutConnections() {
        connections.forEach(connection -> connection.session.disconnect());
    }

    /** Cuts the connection opened as number {@code index}, counted from 0. */
    public void cutConnection(int index) {
        connections.get(index).session.disconnect();
    }

    @Override
    public void goSilent() {
        connections.forEach(connection -> connection.silent = true);
    }

    /** Answers new connections with an error, or accepts them again. */
    public void refuseConnections(boolean refuse) {
        refusingConnections = refuse;
    }

    /** Refuses every request that names this pair, or accepts it again. */
    public void refusePair(String symbol, boolean refuse) {
        if (refuse) {
            refusedStreams.add(stream(symbol));
        } else {
            refusedStreams.remove(stream(symbol));
        }
    }

    /** Whether requests are answered. They take effect in any case. */
    public void answerRequests(boolean answer) {
        answering = answer;
        if (answer) {
            connections.forEach(Connection::answerWaiting);
        }
    }

    /** Whether pings are answered. */
    public void answerPings(boolean answer) {
        answeringPings = answer;
    }

    /** How often new connections are pinged. */
    public void pingEvery(Duration interval) {
        pingInterval = interval;
    }

    /** How far each connection runs behind, in the order in which they open. The rest does not. */
    public void delay(long... ms) {
        delaysMs = ms;
    }

    /** When a connection was asked for, refused or not, on the clock of {@link System#nanoTime}. */
    public List<Long> attempts() {
        return List.copyOf(attempts);
    }

    /** How many connections were ever opened. */
    public int connections() {
        return connections.size();
    }

    public boolean isClosed(int index) {
        return connections.get(index).closed;
    }

    /** Whether this connection was told that it is subscribed to the pair. */
    public boolean isSubscribed(int index, String symbol) {
        return connections.get(index).answered.contains(stream(symbol));
    }

    /** When each message arrived on a connection, pings and pongs included, by {@link System#nanoTime}. */
    public List<Long> messagesOn(int index) {
        return List.copyOf(connections.get(index).receivedNanos);
    }

    /** How many pings arrived on a connection. The answers to our own do not count. */
    public int pingsOn(int index) {
        return connections.get(index).pings.get();
    }

    /** Waits until the adapter has read everything that was sent on a connection before this call. */
    public void awaitRead(int index) {
        Connection connection = connections.get(index);
        // A ping is answered when it is read, and messages are read in order.
        ByteBuffer token = ByteBuffer.allocate(Long.BYTES).putLong(System.nanoTime()).flip();
        connection.session.sendPing(token.duplicate(), Callback.NOOP);
        await("answer to a ping", () -> connection.pongs.contains(token));
    }

    @Override
    public void close() {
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

        private void announceShutdown() {
            send("{\"e\":\"serverShutdown\",\"E\":" + System.currentTimeMillis() + "}");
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
            String method = null;
            long id = 0;
            List<String> streams = new ArrayList<>();
            try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
                parser.nextToken();
                for (String name = parser.nextName(); name != null; name = parser.nextName()) {
                    parser.nextToken();
                    switch (name) {
                        case "method" -> method = parser.getString();
                        case "id" -> id = parser.getLongValue();
                        case "params" -> {
                            while (parser.nextToken() != JsonToken.END_ARRAY) {
                                streams.add(parser.getString());
                            }
                        }
                        default -> parser.skipChildren();
                    }
                }
            }
            request("SUBSCRIBE".equals(method), id, streams);
        }

        private void request(boolean subscribe, long id, List<String> streams) {
            String answer = "{\"result\":null,\"id\":" + id + "}";
            boolean refused = streams.stream().anyMatch(refusedStreams::contains);
            if (refused) {
                answer = "{\"error\":{\"code\":2,\"msg\":\"Invalid request\"},\"id\":" + id + "}";
            } else {
                for (String stream : streams) {
                    if (subscribe) {
                        receivers.merge(stream, new Connection[] {this}, FakeBinance::join);
                    } else {
                        remove(stream);
                    }
                }
            }
            String text = answer;
            waitingAnswers.add(() -> {
                send(text);
                if (subscribe && !refused) {
                    answered.addAll(streams);
                }
            });
            if (answering) {
                answerWaiting();
            }
        }

        private void answerWaiting() {
            for (Runnable answer = waitingAnswers.poll(); answer != null; answer = waitingAnswers.poll()) {
                answer.run();
            }
        }

        private void remove(String stream) {
            answered.remove(stream);
            receivers.computeIfPresent(stream, (s, all) -> {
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

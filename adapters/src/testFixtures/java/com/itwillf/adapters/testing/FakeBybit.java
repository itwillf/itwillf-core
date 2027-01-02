package com.itwillf.adapters.testing;

import com.itwillf.adapters.bybit.BybitAdapter;
import com.itwillf.adapters.bybit.BybitSettings;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.eclipse.jetty.util.Fields;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/** The pair list, the candles and the trade streams of Bybit, with failures on demand. */
public final class FakeBybit extends LocalServer {

    private static final JsonFactory JSON = new JsonFactory();
    private static final int MOST_TOPICS = 10;

    private volatile boolean repeatingIds = true;

    /** On a free port that only this machine can reach. */
    public FakeBybit() {
        this("localhost", 0);
    }

    /** On this port of every network interface. */
    public FakeBybit(int port) {
        this(null, port);
    }

    private FakeBybit(String host, int port) {
        super(host, port, "/v5/public/spot");
        pingEvery(Duration.ofDays(1)); // Bybit waits for ours.
        start();
    }

    /** For this server, with short timings. */
    public BybitSettings settings() {
        return new BybitSettings(URI.create("http://localhost:" + port()), URI.create("ws://localhost:" + port()),
                400, Duration.ofMillis(200), Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofMillis(500), Duration.ofMillis(100), Duration.ofSeconds(1),
                Duration.ofMillis(20),
                // The pair list is read so often here that Bybit's limit would stop it.
                1_000_000, Set.of());
    }

    @Override
    public ExchangeAdapter adapter() {
        return new BybitAdapter(settings());
    }

    /** Whether answers say which request or ping they are about. The real ones do, those in Bybit's examples do not. */
    public void repeatIds(boolean repeat) {
        repeatingIds = repeat;
    }

    @Override
    protected String pairListPath() {
        return "/v5/market/instruments-info";
    }

    @Override
    protected byte[] pairList(Instrument... pairs) {
        StringBuilder json = new StringBuilder("{\"category\":\"spot\",\"list\":[");
        for (int i = 0; i < pairs.length; i++) {
            json.append(i == 0 ? "" : ",").append("{\"symbolId\":").append(i)
                    .append(",\"symbol\":").append(quoted(pairs[i].symbol()))
                    .append(",\"baseCoin\":").append(quoted(pairs[i].base()))
                    .append(",\"quoteCoin\":").append(quoted(pairs[i].quote()))
                    .append("""
                    ,"innovation":"0","status":"Trading","marginTrading":"utaOnly","stTag":"0",\
                    "lotSizeFilter":{"basePrecision":"0.01","minOrderQty":"0.01"},\
                    "priceFilter":{"tickSize":"0.0001"},"symbolType":"","xstockMultiplier":"1"}""");
        }
        return result(json.append("]}")).getBytes(StandardCharsets.UTF_8);
    }

    private static String result(CharSequence result) {
        return "{\"retCode\":0,\"retMsg\":\"OK\",\"result\":" + result + ",\"retExtInfo\":{},\"time\":"
                + System.currentTimeMillis() + "}";
    }

    @Override
    protected String candlesPath() {
        return "/v5/market/kline";
    }

    /** Newest first, from the first trade up to now, those without a trade included. */
    @Override
    protected String candles(Fields query) {
        String symbol = query.getValue("symbol");
        String interval = query.getValue("interval");
        long from = Long.parseLong(query.getValue("start"));
        String end = query.getValue("end");
        long to = end == null ? Long.MAX_VALUE : Long.parseLong(end);
        NavigableMap<Long, Candle> all = new TreeMap<>();
        candles(symbol, 0, Long.MAX_VALUE, Integer.MAX_VALUE)
                .forEach((minute, candle) -> all.merge(start(interval, minute), candle, Candle::then));
        addQuiet(all, interval);
        return result("{\"category\":\"spot\",\"symbol\":" + quoted(symbol) + ",\"list\":["
                + all.subMap(from, true, Math.max(from, to), true).descendingMap().entrySet().stream()
                        .limit(Long.parseLong(query.getValue("limit")))
                        .map(entry -> candle(entry.getKey(), entry.getValue()))
                        .collect(Collectors.joining(",")) + "]}");
    }

    /** They have the last price, and no volume. */
    private static void addQuiet(NavigableMap<Long, Candle> candles, String interval) {
        if (candles.isEmpty()) {
            return;
        }
        double price = 0;
        long now = System.currentTimeMillis();
        for (long at = candles.firstKey(); at <= now; at = next(interval, at)) {
            Candle candle = candles.get(at);
            if (candle == null) {
                candles.put(at, new Candle(new Bar(price, price, price, price, 0, 0, 0), 0, 0));
            } else {
                price = candle.bar().close();
            }
        }
    }

    private static long next(String interval, long start) {
        return switch (interval) {
            case "1" -> start + 60_000;
            case "60" -> start + 3_600_000;
            case "D" -> start + 86_400_000;
            default -> start(interval, start + 32L * 86_400_000); // Some day of the next month.
        };
    }

    private static long start(String interval, long minute) {
        return switch (interval) {
            case "1" -> minute;
            case "60" -> minute / 3_600_000 * 3_600_000;
            case "D" -> minute / 86_400_000 * 86_400_000;
            case "M" -> Instant.ofEpochMilli(minute).atOffset(ZoneOffset.UTC).toLocalDate().withDayOfMonth(1)
                    .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
            default -> throw new IllegalArgumentException(interval);
        };
    }

    private static String candle(long start, Candle candle) {
        Bar bar = candle.bar();
        return "[\"" + start + "\",\"" + bar.open() + "\",\"" + bar.high() + "\",\"" + bar.low() + "\",\""
                + bar.close() + "\",\"" + candle.volume() + "\",\"" + (bar.buyVolume() + bar.sellVolume()) + "\"]";
    }

    @Override
    protected String topic(String symbol) {
        return "publicTrade." + symbol;
    }

    @Override
    protected String tradeMessage(String symbol, String price, String quantity, Side takerSide, long id,
            long timeMs) {
        return message(symbol, timeMs, trade(symbol, price, quantity, takerSide, String.valueOf(id), timeMs));
    }

    /** One message with this many trades, made now, whose ids count up from {@code firstId}. */
    public String messageOf(String symbol, int trades, long firstId) {
        long now = System.currentTimeMillis();
        return message(symbol, now, IntStream.range(0, trades)
                .mapToObj(i -> trade(symbol, "2.0", "3.0", Side.BUY, String.valueOf(firstId + i), now))
                .collect(Collectors.joining(",")));
    }

    private static String message(String symbol, long timeMs, String trades) {
        return "{\"topic\":" + quoted("publicTrade." + symbol) + ",\"type\":\"snapshot\",\"ts\":" + timeMs
                + ",\"data\":[" + trades + "]}";
    }

    private static String trade(String symbol, String price, String quantity, Side takerSide, String id,
            long timeMs) {
        return "{\"T\":" + timeMs + ",\"s\":" + quoted(symbol) + ",\"S\":\""
                + (takerSide == Side.BUY ? "Buy" : "Sell") + "\",\"v\":\"" + quantity + "\",\"p\":\"" + price
                + "\",\"L\":\"PlusTick\",\"i\":\"" + id + "\",\"BT\":false,\"seq\":1783284617}";
    }

    @Override
    protected Asked read(String text) {
        String op = null;
        String id = null;
        List<String> topics = new ArrayList<>();
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
            parser.nextToken();
            for (String name = parser.nextName(); name != null; name = parser.nextName()) {
                parser.nextToken();
                switch (name) {
                    case "op" -> op = parser.getString();
                    case "req_id" -> id = parser.getString();
                    case "args" -> {
                        while (parser.nextToken() != JsonToken.END_ARRAY) {
                            topics.add(parser.getString());
                        }
                    }
                    default -> parser.skipChildren();
                }
            }
        }
        return new Asked(switch (op) {
            case "subscribe" -> Kind.SUBSCRIBE;
            case "unsubscribe" -> Kind.UNSUBSCRIBE;
            case "ping" -> Kind.PING;
            case null, default -> throw new IllegalArgumentException(text);
        }, id, topics);
    }

    @Override
    protected boolean isImpossible(Asked asked) {
        return asked.topics().size() > MOST_TOPICS;
    }

    /** Seen on 2 January 2027. */
    @Override
    protected boolean ignoresRepeats() {
        return true;
    }

    @Override
    protected String answer(Asked asked, boolean accepted) {
        String kind = asked.kind().name().toLowerCase(Locale.ROOT);
        String message = asked.kind() == Kind.PING ? "pong"
                : accepted ? kind
                : isImpossible(asked) ? "args size >" + MOST_TOPICS
                : "Invalid symbol :" + asked.topics();
        return "{\"success\":" + accepted + ",\"ret_msg\":\"" + message
                + "\",\"conn_id\":\"2324d924-aa4d-45b0-a858-7b8be29ab52b\""
                + (repeatingIds ? ",\"req_id\":" + quoted(asked.id()) : "")
                + ",\"op\":\"" + kind + "\"}";
    }
}

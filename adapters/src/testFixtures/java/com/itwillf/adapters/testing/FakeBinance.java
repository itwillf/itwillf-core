package com.itwillf.adapters.testing;

import com.itwillf.adapters.binance.BinanceAdapter;
import com.itwillf.adapters.binance.BinanceSettings;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.jetty.util.Fields;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/** The pair list, the candles and the trade streams of Binance, with failures on demand. */
public final class FakeBinance extends LocalServer {

    private static final JsonFactory JSON = new JsonFactory();

    private final Map<String, String> tradePrefixes = new ConcurrentHashMap<>();

    /** On a free port that only this machine can reach. */
    public FakeBinance() {
        this("localhost", 0);
    }

    /** On this port of every network interface. */
    public FakeBinance(int port) {
        this(null, port);
    }

    private FakeBinance(String host, int port) {
        super(host, port, "/stream");
        start();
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

    @Override
    protected String pairListPath() {
        return "/api/v3/exchangeInfo";
    }

    /** Entries as long as the real ones, about 1.5 KB each. */
    @Override
    protected byte[] pairList(Instrument... pairs) {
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

    @Override
    protected String candlesPath() {
        return "/api/v3/klines";
    }

    @Override
    protected String candles(Fields query) {
        long from = Long.parseLong(query.getValue("startTime"));
        String endTime = query.getValue("endTime");
        long to = endTime == null ? Long.MAX_VALUE : Long.parseLong(endTime);
        StringBuilder json = new StringBuilder("[");
        int limit = Integer.parseInt(query.getValue("limit"));
        candles(query.getValue("symbol"), from, to, limit).entrySet().stream()
                .limit(limit)
                .forEach(entry -> appendKline(json.append(json.length() == 1 ? "" : ","),
                        entry.getKey(), entry.getValue()));
        return json.append(']').toString();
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

    @Override
    protected String topic(String symbol) {
        return symbol.toLowerCase(Locale.ROOT) + "@aggTrade";
    }

    @Override
    protected String tradeMessage(String symbol, String price, String quantity, Side takerSide, long id,
            long timeMs) {
        // As little work as possible, because a load test sends 20,000 of these a second. It has
        // every field of the real message, also those that nobody reads.
        return tradePrefixes.computeIfAbsent(symbol, this::tradePrefix) + id
                + ",\"p\":\"" + price + "\",\"q\":\"" + quantity + "\",\"f\":" + id + ",\"l\":" + id
                + ",\"E\":" + timeMs + ",\"T\":" + timeMs
                + ",\"m\":" + (takerSide == Side.SELL) + ",\"M\":true}}";
    }

    private String tradePrefix(String symbol) {
        return "{\"stream\":" + quoted(topic(symbol)) + ",\"data\":{\"e\":\"aggTrade\",\"s\":" + quoted(symbol)
                + ",\"a\":";
    }

    public void announceShutdown() {
        sendToAll(shutdown());
    }

    /** Only on the connection opened as number {@code index}, counted from 0. */
    public void announceShutdown(int index) {
        sendTo(index, shutdown());
    }

    private static String shutdown() {
        return "{\"e\":\"serverShutdown\",\"E\":" + System.currentTimeMillis() + "}";
    }

    @Override
    protected Asked read(String text) {
        String method = null;
        String id = null;
        List<String> streams = new ArrayList<>();
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
            parser.nextToken();
            for (String name = parser.nextName(); name != null; name = parser.nextName()) {
                parser.nextToken();
                switch (name) {
                    case "method" -> method = parser.getString();
                    case "id" -> id = parser.getString();
                    case "params" -> {
                        while (parser.nextToken() != JsonToken.END_ARRAY) {
                            streams.add(parser.getString());
                        }
                    }
                    default -> parser.skipChildren();
                }
            }
        }
        return new Asked("SUBSCRIBE".equals(method) ? Kind.SUBSCRIBE : Kind.UNSUBSCRIBE, id, streams);
    }

    @Override
    protected String answer(Asked asked, boolean accepted) {
        return accepted ? "{\"result\":null,\"id\":" + asked.id() + "}"
                : "{\"error\":{\"code\":2,\"msg\":\"Invalid request\"},\"id\":" + asked.id() + "}";
    }
}

package com.itwillf.adapters.binance;

import com.itwillf.adapters.common.MarketRest;
import com.itwillf.adapters.common.RateLimitedException;
import com.itwillf.adapters.common.RequestBudget;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Instrument;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/** The Binance REST API. Thread-safe. All requests share one {@link RequestBudget}. */
final class BinanceRest implements MarketRest {

    private static final System.Logger LOG = System.getLogger(BinanceRest.class.getName());
    private static final JsonFactory JSON = new JsonFactory();
    private static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(60);
    /** Binance's longest ban. */
    private static final Duration LONGEST_RETRY_AFTER = Duration.ofDays(3);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final int PAIR_LIST_WEIGHT = 20;
    private static final int CANDLES_WEIGHT = 2;
    private static final long MINUTE_MS = 60_000;

    private final URI rest;
    private final Duration requestTimeout;
    private final HttpClient client;
    private final RequestBudget budget;

    BinanceRest(URI rest, int weightPerMinute) {
        this(rest, weightPerMinute, CONNECT_TIMEOUT, REQUEST_TIMEOUT);
    }

    BinanceRest(URI rest, int weightPerMinute, Duration connectTimeout, Duration requestTimeout) {
        this.rest = rest;
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.budget = new RequestBudget(weightPerMinute, System::nanoTime);
    }

    @Override
    public List<Instrument> instruments() throws IOException, InterruptedException {
        return get("/api/v3/exchangeInfo?symbolStatus=TRADING&showPermissionSets=false", PAIR_LIST_WEIGHT,
                "pair list", BinanceRest::readPairList);
    }

    @Override
    public Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException {
        SortedMap<Long, Bar> minutes = new TreeMap<>();
        if (toMs > fromMs) {
            // Binance includes endTime.
            minutes = get(klines(pair) + "&startTime=" + fromMs + "&endTime=" + (toMs - 1) + "&limit=1000",
                    CANDLES_WEIGHT, "candles", BinanceRest::readCandles);
        }
        return new Candles(pair, minutes);
    }

    @Override
    public OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException {
        SortedMap<Long, Bar> first = get(klines(pair) + "&startTime=0&limit=1", CANDLES_WEIGHT, "candles",
                BinanceRest::readCandles);
        return first.isEmpty() ? OptionalLong.empty() : OptionalLong.of(first.firstKey());
    }

    private static String klines(Instrument pair) {
        return "/api/v3/klines?symbol=" + URLEncoder.encode(pair.symbol(), StandardCharsets.UTF_8)
                + "&interval=1m";
    }

    private interface Body<T> {
        T read(JsonParser parser) throws IOException;
    }

    /** Waits for the weight, sends the request and reads the answer. */
    private <T> T get(String path, int weight, String what, Body<T> reader)
            throws IOException, InterruptedException {
        budget.take(weight);
        HttpRequest request = HttpRequest.newBuilder(rest.resolve(path)).timeout(requestTimeout).build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 429 || status == 418) {
                Duration retryAfter = retryAfter(response);
                budget.blockedFor(retryAfter);
                throw new RateLimitedException("Binance", status, retryAfter);
            }
            if (status != 200) {
                throw new IOException("Binance " + what + ": status " + status);
            }
            // The request timeout ends with the headers, so a stalled body needs its own.
            CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> close(body),
                    CompletableFuture.delayedExecutor(requestTimeout.toMillis(), TimeUnit.MILLISECONDS));
            try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
                return reader.read(parser);
            } catch (JacksonException e) {
                // Jackson wraps what the stream throws, including an interrupted read.
                for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof InterruptedException interrupted) {
                        throw interrupted;
                    }
                }
                throw new IOException("Binance " + what + " could not be read", e);
            } finally {
                deadline.cancel(false);
            }
        }
    }

    /** Breaks off the requests that are still running, and the waits for weight. */
    @Override
    public void close() {
        budget.close();
        client.shutdownNow();
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not abandon a stalled answer", e);
        }
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        String seconds = response.headers().firstValue("Retry-After").orElse("");
        if (!seconds.matches("[0-9]+")) {
            return DEFAULT_RETRY_AFTER;
        }
        // BigInteger, so that a number too long for a long is capped like any other.
        BigInteger longest = BigInteger.valueOf(LONGEST_RETRY_AFTER.toSeconds());
        return Duration.ofSeconds(new BigInteger(seconds).min(longest).longValue());
    }

    private static List<Instrument> readPairList(JsonParser parser) throws IOException {
        List<Instrument> pairs = null;
        if (parser.nextToken() == JsonToken.START_OBJECT) {
            for (String name = parser.nextName(); name != null; name = parser.nextName()) {
                if (parser.nextToken() == JsonToken.START_ARRAY && name.equals("symbols")) {
                    pairs = readSymbols(parser);
                } else {
                    parser.skipChildren();
                }
            }
        }
        if (pairs == null) {
            throw new IOException("Binance pair list has no symbols");
        }
        return pairs;
    }

    private static SortedMap<Long, Bar> readCandles(JsonParser parser) throws IOException {
        require(parser.nextToken() == JsonToken.START_ARRAY);
        SortedMap<Long, Bar> minutes = new TreeMap<>();
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            require(token == JsonToken.START_ARRAY);
            readCandle(parser, minutes);
        }
        return minutes;
    }

    /** One kline: an array whose fields are known by their position. */
    private static void readCandle(JsonParser parser, SortedMap<Long, Bar> minutes) throws IOException {
        long startMs = 0;
        // Open, high, low, close, quote volume and taker buy quote volume.
        double[] values = new double[6];
        int trades = 0;
        int position = 0;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY;
                token = parser.nextToken(), position++) {
            require(token != null);
            switch (position) {
                case 0 -> startMs = parser.getLongValue();
                case 1, 2, 3, 4 -> values[position - 1] = amount(parser);
                case 7 -> values[4] = amount(parser);
                case 8 -> trades = parser.getIntValue();
                case 10 -> values[5] = amount(parser);
                default -> parser.skipChildren();
            }
        }
        require(position > 10 && startMs >= 0 && startMs % MINUTE_MS == 0 && trades >= 0);
        if (trades == 0) {
            minutes.put(startMs, Bar.NONE);
            return;
        }
        require(values[0] > 0 && values[1] > 0 && values[2] > 0 && values[3] > 0);
        minutes.put(startMs, new Bar(values[0], values[1], values[2], values[3],
                values[5], Math.max(0, values[4] - values[5]), trades));
    }

    /** A price or a volume, which Binance sends as text. */
    private static double amount(JsonParser parser) throws IOException {
        try {
            double value = Double.parseDouble(parser.getString());
            require(Double.isFinite(value) && value >= 0);
            return value;
        } catch (NumberFormatException e) {
            throw new IOException("Binance candle makes no sense", e);
        }
    }

    private static void require(boolean sensible) throws IOException {
        if (!sensible) {
            throw new IOException("Binance candle makes no sense");
        }
    }

    private static List<Instrument> readSymbols(JsonParser parser) {
        List<Instrument> pairs = new ArrayList<>();
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token == JsonToken.START_OBJECT) {
                readSymbol(parser, pairs);
            } else {
                parser.skipChildren();
            }
        }
        return pairs;
    }

    private static void readSymbol(JsonParser parser, List<Instrument> pairs) {
        String symbol = null;
        String base = null;
        String quote = null;
        String status = null;
        boolean spot = false;
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            JsonToken value = parser.nextToken();
            String text = value == JsonToken.VALUE_STRING ? parser.getString() : null;
            switch (name) {
                case "symbol" -> symbol = text;
                case "baseAsset" -> base = text;
                case "quoteAsset" -> quote = text;
                case "status" -> status = text;
                case "isSpotTradingAllowed" -> spot = value == JsonToken.VALUE_TRUE;
                default -> { }
            }
            parser.skipChildren();
        }
        if (!spot || !"TRADING".equals(status)) {
            return;
        }
        if (symbol == null || base == null || quote == null) {
            skipped(symbol, "a name is missing");
            return;
        }
        try {
            pairs.add(new Instrument("binance", symbol, base, quote));
        } catch (IllegalArgumentException e) {
            skipped(symbol, e.getMessage());
        }
    }

    private static void skipped(String symbol, String why) {
        // The symbol is untrusted: keep control characters and broken surrogates out of the log.
        String printable = symbol == null ? "(none)" : symbol.replaceAll("\\p{C}", "?");
        LOG.log(System.Logger.Level.WARNING, "Skipping pair {0}: {1}", printable, why);
    }
}

package com.itwillf.adapters.binance;

import com.itwillf.core.market.Instrument;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/** The Binance REST API. */
final class BinanceRest implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(BinanceRest.class.getName());
    private static final JsonFactory JSON = new JsonFactory();
    private static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(60);
    /** Binance's longest ban. */
    private static final Duration LONGEST_RETRY_AFTER = Duration.ofDays(3);

    private final URI exchangeInfo;
    private final Duration requestTimeout;
    private final HttpClient client;

    BinanceRest(URI rest) {
        this(rest, Duration.ofSeconds(10), Duration.ofSeconds(30));
    }

    BinanceRest(URI rest, Duration connectTimeout, Duration requestTimeout) {
        this.exchangeInfo = rest.resolve("/api/v3/exchangeInfo?symbolStatus=TRADING&showPermissionSets=false");
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    /** Every spot pair Binance lists as trading, in Binance's order. */
    List<Instrument> instruments() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(exchangeInfo).timeout(requestTimeout).build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 429 || status == 418) {
                throw new RateLimitedException(status, retryAfter(response));
            }
            if (status != 200) {
                throw new IOException("Binance pair list: status " + status);
            }
            // The request timeout ends with the headers, so a stalled body needs its own.
            CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> close(body),
                    CompletableFuture.delayedExecutor(requestTimeout.toMillis(), TimeUnit.MILLISECONDS));
            try {
                return readPairList(body);
            } catch (JacksonException e) {
                // Jackson wraps what the stream throws, including an interrupted read.
                for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof InterruptedException interrupted) {
                        throw interrupted;
                    }
                }
                throw new IOException("Binance pair list could not be read", e);
            } finally {
                deadline.cancel(false);
            }
        }
    }

    /** Breaks off a request that is still running. */
    @Override
    public void close() {
        client.shutdownNow();
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not abandon the pair list", e);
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

    private static List<Instrument> readPairList(InputStream body) throws IOException {
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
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

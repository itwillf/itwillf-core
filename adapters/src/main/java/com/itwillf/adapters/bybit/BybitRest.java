package com.itwillf.adapters.bybit;

import com.itwillf.adapters.common.MarketRest;
import com.itwillf.adapters.common.RateLimitedException;
import com.itwillf.adapters.common.RequestBudget;
import com.itwillf.adapters.common.RestClient;
import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Instrument;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/** The Bybit REST API. Thread-safe. All requests share one {@link RequestBudget}. */
final class BybitRest implements MarketRest {

    private static final System.Logger LOG = System.getLogger(BybitRest.class.getName());
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** For an endpoint and, no longer documented, for an address. */
    private static final Set<Integer> TOO_MANY_REQUESTS = Set.of(10006, 10018);
    private static final Duration LEAST_RETRY_AFTER = Duration.ofSeconds(1);
    /** How long Bybit wants us to stay away after a 403. */
    private static final Duration LONGEST_RETRY_AFTER = Duration.ofMinutes(10);
    private static final long MINUTE_MS = Duration.ofMinutes(1).toMillis();
    private static final long HOUR_MS = Duration.ofHours(1).toMillis();
    private static final long DAY_MS = Duration.ofDays(1).toMillis();
    /** What traded longer ago is not new to anyone. */
    private static final long OLD_MS = 2 * DAY_MS;

    private final RestClient client;
    private final LongSupplier clockMs;
    private final Set<String> knownStocks;
    /** What was logged last. */
    private volatile Set<String> stocks = Set.of();

    BybitRest(URI rest, int requestsPerMinute, Set<String> knownStocks) {
        this(rest, requestsPerMinute, knownStocks, System::nanoTime, System::currentTimeMillis);
    }

    BybitRest(URI rest, int requestsPerMinute, Set<String> knownStocks, LongSupplier nanoTime,
            LongSupplier clockMs) {
        this.knownStocks = knownStocks;
        this.clockMs = clockMs;
        client = new RestClient("Bybit", rest, 
                new RequestBudget(requestsPerMinute, requestsPerMinute / 4, nanoTime),
                (status, headers) -> status == 403 || status == 429 ? LONGEST_RETRY_AFTER : null,
                CONNECT_TIMEOUT, REQUEST_TIMEOUT);
    }

    @Override
    public List<Instrument> instruments() throws IOException, InterruptedException {
        List<Instrument> pairs = new ArrayList<>();
        Set<String> marked = new TreeSet<>();
        get("/v5/market/instruments-info?category=spot", "pair list", parser -> readPair(parser, pairs, marked));
        if (!marked.isEmpty() && !marked.equals(stocks)) {
            stocks = marked;
            LOG.log(System.Logger.Level.INFO,
                    "Bybit marks these as stocks, but coins.yml does not have them: {0}", String.join(" ", marked));
        }
        return pairs;
    }

    @Override
    public Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException {
        return new Candles(pair, toMs > fromMs ? candles(pair, "1", fromMs, toMs) : new TreeMap<>());
    }

    /**
     * From the first month to its first day, hour and minute. That takes four requests, but is right
     * whichever end of a range Bybit cuts off when there is more than fits an answer. If a finer
     * step shows no trade, the start of the coarser candle is good enough for an old pair.
     */
    @Override
    public OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException {
        OptionalLong first = firstTraded(candles(pair, "M", 0, Long.MAX_VALUE));
        if (first.isEmpty()) {
            return first;
        }
        long month = first.getAsLong();
        long nextMonth = Instant.ofEpochMilli(month).atOffset(ZoneOffset.UTC).plusMonths(1).toInstant()
                .toEpochMilli();
        OptionalLong day = firstTraded(candles(pair, "D", month, nextMonth));
        if (day.isEmpty()) {
            return coarse(month, nextMonth);
        }
        long dayEnd = day.getAsLong() + DAY_MS;
        OptionalLong hour = firstTraded(candles(pair, "60", day.getAsLong(), dayEnd));
        if (hour.isEmpty()) {
            return coarse(day.getAsLong(), dayEnd);
        }
        long hourEnd = hour.getAsLong() + HOUR_MS;
        OptionalLong minute = firstTraded(candles(pair, "1", hour.getAsLong(), hourEnd));
        return minute.isPresent() ? minute : coarse(hour.getAsLong(), hourEnd);
    }

    /** The start of a candle with trades that no finer one shows. */
    private OptionalLong coarse(long startMs, long endMs) throws IOException {
        if (endMs > clockMs.getAsLong() - OLD_MS) {
            throw new IOException("Bybit candles contradict each other"); // Exact, or not at all.
        }
        return OptionalLong.of(startMs);
    }

    /** The start of the first candle with a trade. */
    private static OptionalLong firstTraded(SortedMap<Long, Bar> candles) {
        return candles.entrySet().stream().filter(candle -> !candle.getValue().equals(Bar.NONE))
                .mapToLong(Map.Entry::getKey).findFirst();
    }

    /** Those that start from {@code fromMs} up to {@code toMs}, which is excluded, or without an end. */
    private SortedMap<Long, Bar> candles(Instrument pair, String interval, long fromMs, long toMs)
            throws IOException, InterruptedException {
        SortedMap<Long, Bar> candles = new TreeMap<>();
        get("/v5/market/kline?category=spot&symbol=" + URLEncoder.encode(pair.symbol(), StandardCharsets.UTF_8)
                + "&interval=" + interval + "&start=" + fromMs
                + (toMs == Long.MAX_VALUE ? "" : "&end=" + (toMs - 1)) // Bybit includes the end.
                + "&limit=1000", "candles", parser -> readCandle(parser, candles));
        return candles.subMap(fromMs, toMs);
    }

    @Override
    public void close() {
        client.close();
    }

    private interface Entry {
        /** Reads one entry of the list. The parser is at its first token, and has to end at its last. */
        void read(JsonParser parser) throws IOException;
    }

    private void get(String path, String what, Entry entry) throws IOException, InterruptedException {
        client.get(path, 1, what, (parser, headers) -> {
            readAnswer(parser, headers, what, entry);
            return null;
        });
    }

    /** Every answer has status 200, a code that is 0 if all is well, and a list in its result. */
    private void readAnswer(JsonParser parser, HttpHeaders headers, String what, Entry entry) throws IOException {
        Integer code = null;
        String message = "";
        boolean listed = false;
        if (parser.nextToken() == JsonToken.START_OBJECT) {
            for (String name = parser.nextName(); name != null; name = parser.nextName()) {
                JsonToken value = parser.nextToken();
                if (name.equals("retCode") && value == JsonToken.VALUE_NUMBER_INT) {
                    code = parser.getIntValue();
                } else if (name.equals("retMsg") && value == JsonToken.VALUE_STRING) {
                    message = parser.getString();
                } else if (name.equals("result") && value == JsonToken.START_OBJECT) {
                    listed = readList(parser, what, entry);
                } else {
                    parser.skipChildren();
                }
            }
        }
        if (code != null && TOO_MANY_REQUESTS.contains(code)) {
            throw new RateLimitedException("Bybit", code, retryAfter(headers));
        }
        if (code == null || code != 0) {
            throw new IOException("Bybit " + what + ": code " + code + ", " + printable(message));
        }
        if (!listed) {
            throw new IOException("Bybit " + what + " without a list");
        }
    }

    /** Returns whether there was a list. */
    private static boolean readList(JsonParser parser, String what, Entry entry) throws IOException {
        boolean listed = false;
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            JsonToken value = parser.nextToken();
            if (name.equals("nextPageCursor") && value == JsonToken.VALUE_STRING
                    && !parser.getString().isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "Bybit {0}: there are more pages, which are not read", what);
            } else if (value == JsonToken.START_ARRAY && name.equals("list")) {
                listed = true;
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    entry.read(parser);
                }
            } else {
                parser.skipChildren();
            }
        }
        return listed;
    }

    private Duration retryAfter(HttpHeaders headers) {
        String resetMs = headers.firstValue("X-Bapi-Limit-Reset-Timestamp").orElse("");
        long waitMs = 0;
        if (resetMs.matches("[0-9]+")) {
            // As a BigInteger, a number too long for a long is capped like any other.
            waitMs = new BigInteger(resetMs).subtract(BigInteger.valueOf(clockMs.getAsLong()))
                    .min(BigInteger.valueOf(LONGEST_RETRY_AFTER.toMillis())).longValue();
        }
        return Duration.ofMillis(Math.max(waitMs, LEAST_RETRY_AFTER.toMillis()));
    }

    private void readPair(JsonParser parser, List<Instrument> pairs, Set<String> unknownStocks) {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            parser.skipChildren();
            return;
        }
        String symbol = null;
        String base = null;
        String quote = null;
        String status = null;
        String type = null;
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            String text = parser.nextToken() == JsonToken.VALUE_STRING ? parser.getString() : null;
            switch (name) {
                case "symbol" -> symbol = text;
                case "baseCoin" -> base = text;
                case "quoteCoin" -> quote = text;
                case "status" -> status = text;
                case "symbolType" -> type = text;
                default -> { }
            }
            parser.skipChildren();
        }
        if (!"Trading".equals(status)) {
            return;
        }
        if (symbol == null || base == null || quote == null) {
            skipped(symbol, "a name is missing");
            return;
        }
        try {
            pairs.add(new Instrument("bybit", symbol, base, quote));
        } catch (IllegalArgumentException e) {
            skipped(symbol, e.getMessage());
            return;
        }
        if (type != null && type.endsWith("stocks") && !knownStocks.contains(base)) { // xstocks or mstocks
            unknownStocks.add(printable(base));
        }
    }

    private static void skipped(String symbol, String why) {
        LOG.log(System.Logger.Level.WARNING, "Skipping pair {0}: {1}",
                symbol == null ? "(none)" : printable(symbol), why);
    }

    /** What an exchange sends is untrusted: no control characters or broken surrogates in the log. */
    private static String printable(String text) {
        return text.substring(0, Math.min(text.length(), 200)).replaceAll("\\p{C}", "?");
    }

    /**
     * One candle: an array of texts, known by their position. It says neither who took nor how many
     * trades there were. So the bar gets half of the turnover on each side and one trade; what is
     * worked out from candles uses only the price and the whole volume.
     */
    private static void readCandle(JsonParser parser, SortedMap<Long, Bar> candles) throws IOException {
        require(parser.currentToken() == JsonToken.START_ARRAY);
        long startMs = 0;
        // Open, high, low, close, volume and turnover, which is in the quote currency.
        double[] values = new double[6];
        int position = 0;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY;
                token = parser.nextToken(), position++) {
            if (position > 6) {
                parser.skipChildren();
                continue;
            }
            require(token == JsonToken.VALUE_STRING);
            try {
                if (position == 0) {
                    startMs = Long.parseLong(parser.getString());
                } else {
                    values[position - 1] = Double.parseDouble(parser.getString());
                    require(Double.isFinite(values[position - 1]) && values[position - 1] >= 0);
                }
            } catch (NumberFormatException e) {
                throw new IOException("Bybit candle makes no sense"); // The cause would quote the input.
            }
        }
        require(position > 6 && startMs >= 0 && startMs % MINUTE_MS == 0);
        double turnover = values[5];
        if (turnover == 0) {
            candles.put(startMs, Bar.NONE);
            return;
        }
        require(values[0] > 0 && values[1] > 0 && values[2] > 0 && values[3] > 0);
        candles.put(startMs, new Bar(values[0], values[1], values[2], values[3], turnover / 2, turnover / 2, 1));
    }

    private static void require(boolean sensible) throws IOException {
        if (!sensible) {
            throw new IOException("Bybit candle makes no sense");
        }
    }
}

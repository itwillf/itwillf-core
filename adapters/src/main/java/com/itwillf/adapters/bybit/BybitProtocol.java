package com.itwillf.adapters.bybit;

import com.itwillf.adapters.common.Protocol;
import com.itwillf.adapters.common.StreamMessage;
import com.itwillf.adapters.common.UnreadableMessageException;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.json.JsonFactory;

/** Reads stream messages in one pass, because thousands of trades may come in a second. Writes requests. */
final class BybitProtocol implements Protocol {

    private static final JsonFactory JSON = new JsonFactory();
    private static final String TRADES = "publicTrade.";

    /** The fields we look at. */
    private static final class Fields {
        String topic;
        String op;
        String message;
        String requestId;
        Boolean success;
        /** Null if there was no list. */
        List<RawTrade> data;

        /** The pair whose trades this is about, or null. */
        String tradedSymbol() {
            return topic != null && topic.startsWith(TRADES) && topic.length() > TRADES.length()
                    ? topic.substring(TRADES.length()) : null;
        }

        /** Whether what was read shows that the message is about something else than trades. */
        boolean isNoTrade() {
            return topic != null ? !topic.startsWith(TRADES) : op != null || success != null;
        }
    }

    /** As it was sent. A field is null if it was missing or of another type. */
    private static final class RawTrade {
        String timeMs;
        String symbol;
        String side;
        String quantity;
        String price;
        String id;
        /** Agreed away from the order book, so its price says nothing about the market. */
        boolean block;
    }

    @Override
    public String exchange() {
        return "bybit";
    }

    @Override
    public URI endpoint(URI stream) {
        return stream.resolve("/v5/public/spot");
    }

    @Override
    public String subscribe(long id, List<String> symbols) {
        return request(id, "subscribe", symbols);
    }

    @Override
    public String unsubscribe(long id, List<String> symbols) {
        return request(id, "unsubscribe", symbols);
    }

    @Override
    public String ping(long token) {
        return request(token, "ping", List.of());
    }

    @Override
    public int pairsPerRequest() {
        return 10;
    }

    @Override
    public boolean consecutiveIds() {
        return false;
    }

    private static String request(long id, String op, List<String> symbols) {
        StringWriter text = new StringWriter();
        try (JsonGenerator json = JSON.createGenerator(ObjectWriteContext.empty(), text)) {
            json.writeStartObject();
            json.writeStringProperty("req_id", String.valueOf(id));
            json.writeStringProperty("op", op);
            if (!symbols.isEmpty()) {
                json.writeArrayPropertyStart("args");
                for (String symbol : symbols) {
                    json.writeString(TRADES + symbol);
                }
                json.writeEndArray();
            }
            json.writeEndObject();
        }
        return text.toString();
    }

    @Override
    public StreamMessage parse(String text) throws IOException {
        Fields fields = new Fields();
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new UnreadableMessageException("Bybit message is not a JSON object", null, null);
            }
            read(parser, fields);
            if (parser.nextToken() != null) {
                throw new UnreadableMessageException("Bybit message has text after its end",
                        fields.tradedSymbol(), null);
            }
            return message(fields);
        } catch (RuntimeException e) {
            // Jackson 3 and the Trade constructor both report bad input with unchecked exceptions.
            if (fields.isNoTrade()) {
                return new StreamMessage.Other(); // Broken, but nothing is lost with it.
            }
            // The messages of these two quote the input, control characters included.
            throw new UnreadableMessageException("Unreadable Bybit message", fields.tradedSymbol(),
                    e instanceof JacksonException || e instanceof NumberFormatException ? null : e);
        }
    }

    private static void read(JsonParser parser, Fields fields) {
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            JsonToken value = parser.nextToken();
            String string = value == JsonToken.VALUE_STRING ? parser.getString() : null;
            switch (name) {
                case "topic" -> fields.topic = string;
                case "op" -> fields.op = string;
                case "ret_msg" -> fields.message = string;
                case "req_id" -> fields.requestId = string;
                case "success" -> fields.success = value.isBoolean() ? parser.getBooleanValue() : null;
                case "data" -> {
                    if (value == JsonToken.START_ARRAY && !fields.isNoTrade()) {
                        fields.data = readTrades(parser);
                    }
                }
                default -> { }
            }
            parser.skipChildren();
        }
    }

    private static List<RawTrade> readTrades(JsonParser parser) {
        List<RawTrade> trades = new ArrayList<>();
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            RawTrade trade = new RawTrade();
            if (token == JsonToken.START_OBJECT) {
                readTrade(parser, trade);
            } else {
                parser.skipChildren();
            }
            trades.add(trade);
        }
        return trades;
    }

    private static void readTrade(JsonParser parser, RawTrade trade) {
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            JsonToken value = parser.nextToken();
            String string = value == JsonToken.VALUE_STRING ? parser.getString() : null;
            switch (name) {
                case "T" -> trade.timeMs = value == JsonToken.VALUE_NUMBER_INT ? parser.getString() : null;
                case "s" -> trade.symbol = string;
                case "S" -> trade.side = string;
                case "v" -> trade.quantity = string;
                case "p" -> trade.price = string;
                // Text, according to the documentation.
                case "i" -> trade.id = value == JsonToken.VALUE_NUMBER_INT ? parser.getString() : string;
                case "BT" -> trade.block = value == JsonToken.VALUE_TRUE;
                default -> { }
            }
            parser.skipChildren();
        }
    }

    private static StreamMessage message(Fields fields) throws IOException {
        String symbol = fields.tradedSymbol();
        if (symbol != null) {
            return trades(fields.data, symbol);
        }
        if (fields.isNoTrade()) {
            return fields.topic == null ? answer(fields) : new StreamMessage.Other();
        }
        if (fields.data != null) {
            throw new UnreadableMessageException("Bybit message does not say what it is about", null, null);
        }
        return new StreamMessage.Other();
    }

    private static StreamMessage answer(Fields fields) {
        boolean silent = fields.requestId == null || fields.requestId.isEmpty();
        if (!silent && !isNumber(fields.requestId)) {
            return new StreamMessage.Other(); // About nothing that we sent.
        }
        if ("pong".equals(fields.op) || "ping".equals(fields.op) && "pong".equals(fields.message)) {
            return new StreamMessage.Pong(silent ? StreamMessage.Pong.NO_TOKEN : Long.parseLong(fields.requestId));
        }
        if (fields.success != null && (fields.op == null || fields.op.equals("subscribe")
                || fields.op.equals("unsubscribe"))) {
            return new StreamMessage.Reply(silent ? StreamMessage.Reply.NO_ID : Long.parseLong(fields.requestId),
                    fields.success, !fields.success && saysAlready(fields.message));
        }
        return new StreamMessage.Other();
    }

    /** "already subscribed", in whatever words. */
    private static boolean saysAlready(String message) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        return text.contains("already") && text.contains("subscri");
    }

    private static StreamMessage trades(List<RawTrade> data, String symbol) throws IOException {
        if (data == null) {
            throw new UnreadableMessageException("Bybit message without trades", symbol, null);
        }
        List<Trade> trades = new ArrayList<>(data.size());
        for (RawTrade raw : data) {
            if (raw.block) {
                continue;
            }
            if (raw.timeMs == null || raw.quantity == null || raw.price == null || raw.id == null
                    || raw.id.isEmpty() || !symbol.equals(raw.symbol)) {
                throw new UnreadableMessageException("Bybit trade with a field missing or of another pair",
                        symbol, null);
            }
            long timeMs = Long.parseLong(raw.timeMs);
            if (timeMs <= 0) {
                throw new UnreadableMessageException("Bybit trade with an impossible time", symbol, null);
            }
            trades.add(new Trade("bybit", symbol, Double.parseDouble(raw.price),
                    Double.parseDouble(raw.quantity), side(raw.side, symbol), timeMs, id(raw.id)));
        }
        return trades.isEmpty() ? new StreamMessage.Other() : new StreamMessage.Trades(trades);
    }

    private static Side side(String taker, String symbol) throws IOException {
        return switch (taker) {
            case "Buy" -> Side.BUY;
            case "Sell" -> Side.SELL;
            case null, default -> throw new UnreadableMessageException("Bybit trade without a side", symbol, null);
        };
    }

    /** The id itself if it is a number, else the first 64 bits of its SHA-256. */
    private static long id(String text) {
        if (isNumber(text)) {
            return Long.parseLong(text);
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(hash).getLong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // Every Java platform has it.
        }
    }

    /** Whether it has digits only and fits a long. */
    private static boolean isNumber(String text) {
        if (text.isEmpty() || !text.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return false;
        }
        try {
            Long.parseLong(text);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}

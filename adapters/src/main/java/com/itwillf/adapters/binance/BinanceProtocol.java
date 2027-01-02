package com.itwillf.adapters.binance;

import com.itwillf.adapters.common.Protocol;
import com.itwillf.adapters.common.StreamMessage;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.json.JsonFactory;

/** Reads stream messages in one pass, because thousands arrive every second. Writes requests. */
final class BinanceProtocol implements Protocol {

    private static final JsonFactory JSON = new JsonFactory();

    /** The fields we look at, wherever a message carries them. */
    private static final class Fields {
        String event;
        String symbol;
        String price;
        String quantity;
        Long tradeId;
        Long timeMs;
        Boolean buyerIsMaker;
        Long requestId;
        boolean result;
        boolean error;
    }

    @Override
    public String exchange() {
        return "binance";
    }

    @Override
    public URI endpoint(URI stream) {
        return stream.resolve("/stream");
    }

    @Override
    public String subscribe(long id, List<String> symbols) {
        return request(id, "SUBSCRIBE", symbols);
    }

    @Override
    public String unsubscribe(long id, List<String> symbols) {
        return request(id, "UNSUBSCRIBE", symbols);
    }

    @Override
    public String ping(long token) {
        return null;
    }

    @Override
    public int pairsPerRequest() {
        return 100;
    }

    @Override
    public boolean consecutiveIds() {
        return true;
    }

    @Override
    public StreamMessage parse(String text) throws IOException {
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IOException("Binance message is not a JSON object");
            }
            Fields fields = new Fields();
            read(parser, fields, true);
            if (parser.nextToken() != null) {
                throw new IOException("Binance message has text after its end");
            }
            return message(fields);
        } catch (RuntimeException e) {
            // Jackson 3 and the Trade constructor both report bad input with unchecked exceptions.
            // The messages of these two quote the input, control characters included.
            throw new IOException("Unreadable Binance message",
                    e instanceof JacksonException || e instanceof NumberFormatException ? null : e);
        }
    }

    private static String request(long id, String method, List<String> symbols) {
        StringWriter text = new StringWriter();
        try (JsonGenerator json = JSON.createGenerator(ObjectWriteContext.empty(), text)) {
            json.writeStartObject();
            json.writeStringProperty("method", method);
            json.writeArrayPropertyStart("params");
            for (String symbol : symbols) {
                json.writeString(symbol.toLowerCase(Locale.ROOT) + "@aggTrade");
            }
            json.writeEndArray();
            json.writeNumberProperty("id", id);
            json.writeEndObject();
        }
        return text.toString();
    }

    /** Reads the rest of an object. The envelope of a combined stream keeps the event under "data". */
    private static void read(JsonParser parser, Fields fields, boolean envelope) {
        for (String name = parser.nextName(); name != null; name = parser.nextName()) {
            JsonToken value = parser.nextToken();
            String string = value == JsonToken.VALUE_STRING ? parser.getString() : null;
            switch (name) {
                case "e" -> fields.event = string;
                case "s" -> fields.symbol = string;
                case "p" -> fields.price = string;
                case "q" -> fields.quantity = string;
                case "a" -> fields.tradeId = number(parser);
                case "T" -> fields.timeMs = number(parser);
                case "m" -> fields.buyerIsMaker = value.isBoolean() ? parser.getBooleanValue() : null;
                case "id" -> fields.requestId = number(parser);
                case "result" -> fields.result = true;
                case "error", "code" -> fields.error = true;
                case "data" -> {
                    if (envelope && value == JsonToken.START_OBJECT) {
                        read(parser, fields, false);
                    }
                }
                default -> { }
            }
            parser.skipChildren();
        }
    }

    /** Converted only for the fields we read: an ignored one may not fit in a long. */
    private static Long number(JsonParser parser) {
        return parser.currentToken() == JsonToken.VALUE_NUMBER_INT ? parser.getLongValue() : null;
    }

    private static StreamMessage message(Fields fields) throws IOException {
        if ("aggTrade".equals(fields.event)) {
            return trade(fields);
        }
        if ("serverShutdown".equals(fields.event)) {
            return new StreamMessage.Closing();
        }
        if (fields.event == null && fields.requestId != null && (fields.result || fields.error)) {
            return new StreamMessage.Reply(fields.requestId, !fields.error);
        }
        if (fields.event == null && fields.error) {
            return new StreamMessage.Reply(StreamMessage.Reply.NO_ID, false);
        }
        return new StreamMessage.Other();
    }

    private static StreamMessage trade(Fields fields) throws IOException {
        if (fields.symbol == null || fields.price == null || fields.quantity == null
                || fields.tradeId == null || fields.timeMs == null || fields.buyerIsMaker == null) {
            throw new IOException("Binance trade with a field missing");
        }
        if (fields.timeMs <= 0 || fields.tradeId < 0) {
            throw new IOException("Binance trade with an impossible time or id");
        }
        // When the buyer's order was resting on the book, the seller took it.
        Side takerSide = fields.buyerIsMaker ? Side.SELL : Side.BUY;
        return new StreamMessage.Trades(List.of(new Trade("binance", fields.symbol, Double.parseDouble(fields.price),
                Double.parseDouble(fields.quantity), takerSide, fields.timeMs, fields.tradeId)));
    }
}

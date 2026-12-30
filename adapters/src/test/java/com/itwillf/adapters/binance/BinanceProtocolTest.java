package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.adapters.common.StreamMessage;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class BinanceProtocolTest {

    private static final String TRADE = """
            {"stream":"bnbbtc@aggTrade","data":{"e":"aggTrade","E":1672515782140,"s":"BNBBTC","a":12345,\
            "p":"0.001","q":"100","f":100,"l":105,"T":1672515782136,"m":true,"M":true}}""";

    private static StreamMessage parse(String text) throws IOException {
        return new BinanceProtocol().parse(text);
    }

    private static StreamMessage trade(Side side) {
        return new StreamMessage.Trades(List.of(
                new Trade("binance", "BNBBTC", 0.001, 100, side, 1672515782136L, 12345)));
    }

    @Test
    void readsATrade() throws IOException {
        assertEquals(trade(Side.SELL), parse(TRADE));
    }

    @Test
    void theBuyerTookWhenTheMakerSold() throws IOException {
        assertEquals(trade(Side.BUY), parse(TRADE.replace("\"m\":true", "\"m\":false")));
    }

    @Test
    void readsReplies() throws IOException {
        assertEquals(new StreamMessage.Reply(3, true), parse("{\"result\":null,\"id\":3}"));
        assertEquals(new StreamMessage.Reply(3, false), parse("{\"code\":2,\"msg\":\"bad\",\"id\":3}"));
        assertEquals(new StreamMessage.Reply(3, false),
                parse("{\"error\":{\"code\":2,\"msg\":\"bad\"},\"id\":3}"));
    }

    @Test
    void readsClosing() throws IOException {
        assertEquals(new StreamMessage.Closing(),
                parse("{\"e\":\"serverShutdown\",\"E\":1672515782140}"));
        assertEquals(new StreamMessage.Closing(),
                parse("{\"stream\":\"!serverShutdown\",\"data\":{\"e\":\"serverShutdown\",\"E\":1}}"));
    }

    @Test
    void ignoresNewFieldsAndEventTypes() throws IOException {
        assertEquals(trade(Side.SELL), parse(TRADE
                .replace("\"M\":true", "\"M\":true,\"id\":9,\"x\":{\"p\":\"5\",\"data\":[1,{}]},\"data\":{\"s\":\"X\"}")
                .replace("\"stream\"", "\"new\":[{\"e\":\"other\"}],\"stream\"")));
        assertEquals(new StreamMessage.Other(), parse("{\"stream\":\"a@b\",\"data\":{\"e\":\"24hrTicker\"}}"));
        assertEquals(new StreamMessage.Other(), parse("{}"));
        assertEquals(new StreamMessage.Other(), parse("{\"id\":\"abc\",\"result\":null}"));
    }

    @Test
    void readsTheFirstTradeId() throws IOException {
        assertEquals(new StreamMessage.Trades(List.of(
                new Trade("binance", "BNBBTC", 0.001, 100, Side.SELL, 1672515782136L, 0))),
                parse(TRADE.replace("12345", "0")));
    }

    @Test
    void ignoresANumberTooLargeInAFieldItDoesNotRead() throws IOException {
        assertEquals(trade(Side.SELL),
                parse(TRADE.replace("\"M\":true", "\"M\":true,\"Z\":99999999999999999999999")));
    }

    @Test
    void refusesATradeWithFieldsMissingOrImpossible() {
        String[][] changes = {
                {"\"s\":\"BNBBTC\",", ""}, {"\"a\":12345,", ""}, {"\"p\":\"0.001\",", ""},
                {"\"q\":\"100\",", ""}, {"\"T\":1672515782136,", ""}, {"\"m\":true,", ""},
                {"\"0.001\"", "\"0\""}, {"\"0.001\"", "\"-1\""}, {"\"0.001\"", "\"NaN\""},
                {"\"0.001\"", "\"Infinity\""}, {"\"0.001\"", "\"abc\""}, {"\"0.001\"", "\"\""},
                {"\"0.001\"", "null"}, {"\"100\"", "\"1e999\""}, {"\"BNBBTC\"", "null"},
                {"\"BNBBTC\"", "{}"}, {"12345", "\"12345\""}, {"12345", "99999999999999999999"},
                {"1672515782136", "1.5"}, {"\"m\":true", "\"m\":\"true\""},
                {"1672515782136", "0"}, {"1672515782136", "-1"}, {"12345", "-5"}};
        for (String[] change : changes) {
            String text = TRADE.replace(change[0], change[1]);
            assertThrows(IOException.class, () -> parse(text), text);
        }
    }

    @Test
    void whatItThrowsDoesNotQuoteTheInput() {
        IOException thrown = assertThrows(IOException.class,
                () -> parse(TRADE.replace("\"0.001\"", "\"1\\u001b[31m\\n\"")));

        assertNull(thrown.getCause());
        // Jackson's message would have the word in it.
        assertNull(assertThrows(IOException.class, () -> parse("\u001b[31m")).getCause());
        assertNull(assertThrows(IOException.class, () -> parse("{\"a\":x\u001b[31m}")).getCause());
    }

    @Test
    void throwsNothingButIOExceptionForBrokenText() {
        for (String text : new String[] {"", "   ", "hello", "{", "[]", "5", "null", "{\"a\":}", "{\"a\":1}x",
                "{\"a\":1}{", "{\"data\":{", "{\"a\":\"\\q\"}", "[".repeat(10_000),
                "{\"x\":" + "[".repeat(10_000)}) {
            assertThrows(IOException.class, () -> parse(text), text);
        }
        for (int end = 0; end < TRADE.length(); end++) {
            String text = TRADE.substring(0, end);
            assertThrows(IOException.class, () -> parse(text), text);
        }
    }

    @Test
    void anErrorWithoutAnIdIsARefusal() throws Exception {
        assertEquals(new StreamMessage.Reply(StreamMessage.Reply.NO_ID, false),
                parse("{\"error\":{\"code\":3,\"msg\":\"Invalid JSON\"},\"id\":null}"));
    }

    @Test
    void writesRequestsForAnySymbol() {
        assertEquals("{\"method\":\"SUBSCRIBE\",\"params\":[\"btcusdt@aggTrade\",\"币安人生usdt@aggTrade\","
                + "\"a\\\"\\\\b@aggTrade\"],\"id\":7}",
                new BinanceProtocol().subscribe(7, List.of("BTCUSDT", "币安人生USDT", "A\"\\B")));
    }
}

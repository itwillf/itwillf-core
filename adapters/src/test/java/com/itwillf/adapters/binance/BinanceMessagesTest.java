package com.itwillf.adapters.binance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class BinanceMessagesTest {

    private static final String TRADE = """
            {"stream":"bnbbtc@aggTrade","data":{"e":"aggTrade","E":1672515782140,"s":"BNBBTC","a":12345,\
            "p":"0.001","q":"100","f":100,"l":105,"T":1672515782136,"m":true,"M":true}}""";

    private static BinanceMessage parse(String text) throws IOException {
        return BinanceMessages.parse(text);
    }

    private static BinanceMessage trade(Side side) {
        return new BinanceMessage.AggTrade(
                new Trade("binance", "BNBBTC", 0.001, 100, side, 1672515782136L, 12345));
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
        assertEquals(new BinanceMessage.Reply(3, true), parse("{\"result\":null,\"id\":3}"));
        assertEquals(new BinanceMessage.Reply(3, false), parse("{\"code\":2,\"msg\":\"bad\",\"id\":3}"));
        assertEquals(new BinanceMessage.Reply(3, false),
                parse("{\"error\":{\"code\":2,\"msg\":\"bad\"},\"id\":3}"));
    }

    @Test
    void readsServerShutdown() throws IOException {
        assertEquals(new BinanceMessage.ServerShutdown(),
                parse("{\"e\":\"serverShutdown\",\"E\":1672515782140}"));
        assertEquals(new BinanceMessage.ServerShutdown(),
                parse("{\"stream\":\"!serverShutdown\",\"data\":{\"e\":\"serverShutdown\",\"E\":1}}"));
    }

    @Test
    void ignoresNewFieldsAndEventTypes() throws IOException {
        assertEquals(trade(Side.SELL), parse(TRADE
                .replace("\"M\":true", "\"M\":true,\"id\":9,\"x\":{\"p\":\"5\",\"data\":[1,{}]},\"data\":{\"s\":\"X\"}")
                .replace("\"stream\"", "\"new\":[{\"e\":\"other\"}],\"stream\"")));
        assertEquals(new BinanceMessage.Other(), parse("{\"stream\":\"a@b\",\"data\":{\"e\":\"24hrTicker\"}}"));
        assertEquals(new BinanceMessage.Other(), parse("{}"));
        assertEquals(new BinanceMessage.Other(), parse("{\"id\":\"abc\",\"result\":null}"));
    }

    @Test
    void readsTheFirstTradeId() throws IOException {
        assertEquals(new BinanceMessage.AggTrade(
                new Trade("binance", "BNBBTC", 0.001, 100, Side.SELL, 1672515782136L, 0)),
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
        assertEquals(new BinanceMessage.Reply(BinanceMessage.Reply.NO_ID, false),
                parse("{\"error\":{\"code\":3,\"msg\":\"Invalid JSON\"},\"id\":null}"));
    }

    @Test
    void writesRequestsForAnySymbol() {
        assertEquals("{\"method\":\"SUBSCRIBE\",\"params\":[\"btcusdt@aggTrade\",\"币安人生usdt@aggTrade\","
                + "\"a\\\"\\\\b@aggTrade\"],\"id\":7}",
                BinanceMessages.request(7, "SUBSCRIBE", List.of("BTCUSDT", "币安人生USDT", "A\"\\B")));
    }
}

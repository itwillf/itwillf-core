package com.itwillf.adapters.bybit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.itwillf.adapters.common.StreamMessage;
import com.itwillf.adapters.common.UnreadableMessageException;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The messages have the form of the examples in Bybit's documentation. */
class BybitProtocolTest {

    private static final String UUID = "20f43950-d8dd-5b31-9112-a178eb6023af";
    private static final String TRADES = """
            {"topic":"publicTrade.BTCUSDT","type":"snapshot","ts":1672304486868,"data":[\
            {"T":1672304486865,"s":"BTCUSDT","S":"Buy","v":"0.001","p":"16578.50","L":"PlusTick",\
            "i":"2290000000061666327","BT":false,"seq":1783284617},\
            {"T":1672304486866,"s":"BTCUSDT","S":"Sell","v":"2","p":"16578","L":"MinusTick",\
            "i":"2290000000061666328","BT":false,"seq":1783284617}]}""";

    private static StreamMessage parse(String text) throws IOException {
        return new BybitProtocol().parse(text);
    }

    private static long idOf(String id) throws IOException {
        var trades = (StreamMessage.Trades) parse(TRADES.replace("2290000000061666327", id));
        return trades.trades().getFirst().id();
    }

    private static UnreadableMessageException unreadable(String text) {
        return assertThrows(UnreadableMessageException.class, () -> parse(text), text);
    }

    @Test
    void readsEveryTradeOfAMessage() throws IOException {
        var expected = new StreamMessage.Trades(List.of(
                new Trade("bybit", "BTCUSDT", 16578.5, 0.001, Side.BUY, 1672304486865L, 2290000000061666327L),
                new Trade("bybit", "BTCUSDT", 16578, 2, Side.SELL, 1672304486866L, 2290000000061666328L)));

        assertEquals(expected, parse(TRADES));
        // The order of the fields is not promised, and new ones may come.
        String data = TRADES.substring(TRADES.indexOf("\"data\""), TRADES.length() - 1);
        assertEquals(expected, parse("{\"new\":[{\"p\":1}]," + data + ",\"topic\":\"publicTrade.BTCUSDT\"}"));
        assertEquals(expected, parse(TRADES.replace("\"seq\"", "\"x\":{\"p\":\"5\",\"i\":[1]},\"seq\"")));
    }

    @Test
    void anIdThatIsANumberIsKept() throws IOException {
        assertEquals(2290000000061666327L, idOf("2290000000061666327"));
        assertEquals(0, idOf("0"));
        assertEquals(Long.MAX_VALUE, idOf("9223372036854775807"));
        assertEquals(7, ((StreamMessage.Trades) parse(TRADES.replace("\"2290000000061666327\"", "7")))
                .trades().getFirst().id());
    }

    @Test
    void anyOtherIdIsTurnedIntoANumber() throws IOException {
        // The start of its SHA-256, worked out with sha256sum.
        assertEquals(0x732c06814a004b53L, idOf(UUID));
        assertNotEquals(idOf(UUID), idOf(UUID.replace("af", "ae")));
        assertNotEquals(idOf("9223372036854775808"), idOf("9223372036854775809"));
        assertNotEquals(5, idOf("+5"));
        assertNotEquals(-5, idOf("-5"));
    }

    @Test
    void readsReplies() throws IOException {
        assertEquals(new StreamMessage.Reply(7, true),
                parse("{\"success\":true,\"ret_msg\":\"\",\"conn_id\":\"c\",\"req_id\":\"7\",\"op\":\"subscribe\"}"));
        assertEquals(new StreamMessage.Reply(8, true),
                parse("{\"success\":true,\"ret_msg\":\"\",\"conn_id\":\"c\",\"req_id\":\"8\",\"op\":\"unsubscribe\"}"));
        assertEquals(new StreamMessage.Reply(7, false),
                parse("{\"success\":false,\"ret_msg\":\"bad\",\"req_id\":\"7\",\"op\":\"subscribe\"}"));
        assertEquals(new StreamMessage.Reply(7, false),
                parse("{\"success\":false,\"ret_msg\":\"bad\",\"req_id\":\"7\"}"));
    }

    /** Received on 2 January 2027. */
    @Test
    void readsWhatBybitReallySends() throws IOException {
        assertEquals(new StreamMessage.Trades(List.of(new Trade("bybit", "ETHUSDT", 1489.56, 0.01871, Side.BUY,
                        1798906987366L, 2280000001841173389L))),
                parse("""
                        {"topic":"publicTrade.ETHUSDT","ts":1798906987367,"type":"snapshot","data":[\
                        {"i":"2280000001841173389","T":1798906987366,"p":"1489.56","v":"0.01871","S":"Buy",\
                        "seq":192024863469,"s":"ETHUSDT","BT":false,"RPI":false}]}"""));
        assertEquals(new StreamMessage.Reply(1, true), parse("""
                {"success":true,"ret_msg":"subscribe","conn_id":"c-3cszx","req_id":"1","op":"subscribe"}"""));
        assertEquals(new StreamMessage.Reply(6, true), parse("""
                {"success":true,"ret_msg":"unsubscribe","conn_id":"c-2ryw1","req_id":"6","op":"unsubscribe"}"""));
        assertEquals(new StreamMessage.Reply(1, false), parse("""
                {"success":false,"ret_msg":"Invalid symbol :[publicTrade.NOSUCHPAIRUSDT]",\
                "conn_id":"c-2ryw1","req_id":"1","op":"subscribe"}"""));
        assertEquals(new StreamMessage.Reply(1, false), parse("""
                {"success":false,"ret_msg":"args size >10","conn_id":"c-3d6ch","req_id":"1","op":"subscribe"}"""));
        assertEquals(new StreamMessage.Pong(10), parse("""
                {"success":true,"ret_msg":"pong","conn_id":"c-3cszx","req_id":"10","op":"ping"}"""));
    }

    @Test
    void whatItThrowsDoesNotQuoteTheInput() {
        UnreadableMessageException thrown = unreadable(TRADES.replace("\"16578\"", "\"1\\u001b[31m\\n\""));

        assertNull(thrown.getCause());
        assertEquals("Unreadable Bybit message", thrown.getMessage());
        // Jackson's message would have the word in it.
        assertNull(unreadable("\u001b[31m").getCause());
        assertNull(unreadable("{\"a\":x\u001b[31m}").getCause());
    }

    /** They are agreed away from the order book, at a price that says nothing about the market. */
    @Test
    void leavesOutBlockTrades() throws IOException {
        String second = "28\",\"BT\":";
        var both = (StreamMessage.Trades) parse(TRADES);

        assertEquals(new StreamMessage.Trades(both.trades().subList(0, 1)),
                parse(TRADES.replace(second + "false", second + "true")));
        assertEquals(new StreamMessage.Other(), parse(TRADES.replace("\"BT\":false", "\"BT\":true")));
        assertEquals(both, parse(TRADES.replace("\"BT\":false,", "")));
    }

    /** As in Bybit's examples. */
    @Test
    void readsRepliesThatDoNotSayWhatTheyAnswer() throws IOException {
        long none = StreamMessage.Reply.NO_ID;
        assertEquals(new StreamMessage.Reply(none, true),
                parse("{\"success\":true,\"ret_msg\":\"\",\"conn_id\":\"c\",\"op\":\"subscribe\"}"));
        assertEquals(new StreamMessage.Reply(none, false),
                parse("{\"success\":false,\"ret_msg\":\"bad\",\"req_id\":\"\",\"op\":\"subscribe\"}"));
    }

    @Test
    void readsPongs() throws IOException {
        String pong = "{\"success\":true,\"ret_msg\":\"pong\",\"conn_id\":\"c\",\"op\":\"ping\"}";
        assertEquals(new StreamMessage.Pong(StreamMessage.Pong.NO_TOKEN), parse(pong));
        assertEquals(new StreamMessage.Pong(StreamMessage.Pong.NO_TOKEN),
                parse(pong.replace("\"op\"", "\"req_id\":\"\",\"op\"")));
        assertEquals(new StreamMessage.Pong(8), parse(pong.replace("\"op\"", "\"req_id\":\"8\",\"op\"")));
        // The form that Bybit's other streams use.
        assertEquals(new StreamMessage.Pong(8),
                parse("{\"req_id\":\"8\",\"op\":\"pong\",\"args\":[\"1675418560633\"],\"conn_id\":\"c\"}"));
    }

    @Test
    void messagesItDoesNotKnowAreNoLoss() throws IOException {
        for (String text : new String[] {"{}", "{\"topic\":\"tickers.BTCUSDT\",\"data\":[{\"s\":\"BTCUSDT\"}]}",
                "{\"topic\":\"tickers.BTCUSDT\",\"data\":[", "{\"success\":true,\"op\":\"auth\"}",
                "{\"success\":true,\"ret_msg\":", "{\"op\":\"maintenance\",\"data\":[1]}",
                "{\"req_id\":\"abc\",\"success\":true,\"op\":\"subscribe\"}", "{\"status\":\"x\",\"data\":{}}",
                "{\"topic\":\"publicTrade.BTCUSDT\",\"data\":[]}"}) {
            assertEquals(new StreamMessage.Other(), parse(text), text);
        }
    }

    @Test
    void aTradeThatMakesNoSenseIsUnreadableForItsPair() {
        String[][] changes = {
                {"\"S\":\"Sell\",", ""}, {"\"Sell\"", "\"sell\""}, {"\"Sell\"", "null"},
                {"\"p\":\"16578\",", ""}, {"\"16578\"", "\"0\""}, {"\"16578\"", "\"-1\""},
                {"\"16578\"", "\"NaN\""}, {"\"16578\"", "\"abc\""}, {"\"16578\"", "null"},
                {"\"v\":\"2\",", ""}, {"\"v\":\"2\"", "\"v\":\"0\""}, {"\"v\":\"2\"", "\"v\":\"1e999\""},
                {"\"T\":1672304486866,", ""}, {"1672304486866", "0"}, {"1672304486866", "1.5"},
                {"1672304486866", "99999999999999999999"}, {"\"i\":\"2290000000061666328\",", ""},
                {"\"2290000000061666328\"", "\"\""}, {"\"2290000000061666328\"", "{}"},
                {"6866,\"s\":\"BTCUSDT\"", "6866,\"s\":\"ETHUSDT\""}, {"6866,\"s\":\"BTCUSDT\",", "6866,"},
                {"\"data\":[", "\"data\":[7,"}, {"\"data\":[", "\"data\":null,\"x\":["},
                {"\"data\":[", "\"x\":["}, {"}]}", "}]}x"}, {"}]}", "}]"}};
        for (String[] change : changes) {
            String text = TRADES.replace(change[0], change[1]);
            assertNotEquals(TRADES, text, change[0]);
            assertEquals("BTCUSDT", unreadable(text).symbol(), text);
        }
        for (int end = TRADES.indexOf(','); end < TRADES.length(); end++) {
            assertEquals("BTCUSDT", unreadable(TRADES.substring(0, end)).symbol());
        }
    }

    @Test
    void whatMayHaveBeenTradesOfAnyPairIsUnreadableForAll() {
        for (String text : new String[] {"", "   ", "hello", "{", "[]", "5", "null", "{\"topic\":\"publicTr",
                "{\"a\":1}x", "{\"topic\":5,\"data\":[{}]}", "{\"data\":[{\"s\":\"BTCUSDT\"}]}",
                "{\"topic\":\"publicTrade.\",\"data\":[{}]}", "{\"ts\":1,", "[".repeat(10_000),
                "{\"x\":" + "[".repeat(10_000)}) {
            assertNull(unreadable(text).symbol(), text);
        }
    }

    @Test
    void writesRequestsForAnySymbol() {
        BybitProtocol protocol = new BybitProtocol();

        assertEquals("{\"req_id\":\"7\",\"op\":\"subscribe\",\"args\":[\"publicTrade.BTCUSDT\","
                + "\"publicTrade.币安人生USDT\",\"publicTrade.a\\\"\\\\b\"]}",
                protocol.subscribe(7, List.of("BTCUSDT", "币安人生USDT", "a\"\\b")));
        assertEquals("{\"req_id\":\"9\",\"op\":\"unsubscribe\",\"args\":[\"publicTrade.BTCUSDT\"]}",
                protocol.unsubscribe(9, List.of("BTCUSDT")));
        assertEquals("{\"req_id\":\"8\",\"op\":\"ping\"}", protocol.ping(8));
    }
}

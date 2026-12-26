package com.itwillf.adapters.binance;

import com.itwillf.core.market.Trade;

/** One message from a Binance stream connection. */
sealed interface BinanceMessage {

    record AggTrade(Trade trade) implements BinanceMessage {}

    /** The answer to a request we sent, such as a subscription. */
    record Reply(long id, boolean ok) implements BinanceMessage {
        /** The id of an error that does not say which request it is about. */
        static final long NO_ID = -1;
    }

    /** The answer to a ping that carried this number. */
    record Pong(long token) implements BinanceMessage {}

    record ServerShutdown() implements BinanceMessage {}

    /** Anything we have no use for. */
    record Other() implements BinanceMessage {}
}

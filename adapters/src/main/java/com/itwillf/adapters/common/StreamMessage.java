package com.itwillf.adapters.common;

import com.itwillf.core.market.Trade;
import java.util.List;

/** One message from a stream connection. */
public sealed interface StreamMessage {

    /** Trades of one pair, oldest first. */
    record Trades(List<Trade> trades) implements StreamMessage {}

    /** The answer to a request we sent, such as a subscription. */
    record Reply(long id, boolean ok) implements StreamMessage {
        /** The id of an answer that does not say which request it is about. */
        public static final long NO_ID = -1;
    }

    /** The answer to a ping that carried this number. */
    record Pong(long token) implements StreamMessage {
        /** The token of an answer that does not say which ping it is about. */
        public static final long NO_TOKEN = -1;
    }

    /** The exchange is about to close this connection. */
    record Closing() implements StreamMessage {}

    /** Anything we have no use for. */
    record Other() implements StreamMessage {}
}

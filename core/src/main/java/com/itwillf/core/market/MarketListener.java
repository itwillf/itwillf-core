package com.itwillf.core.market;

import java.util.Set;

/** Receives market events. Calls for one connection come in order, from one thread at a time. */
public interface MarketListener {

    /** Every trade from {@code fromMs} on is delivered for these pairs. */
    void onCovered(int connection, Set<Instrument> pairs, long fromMs);

    /** These pairs are no longer watched on this connection. */
    void onDropped(int connection, Set<String> symbols);

    void onTrade(int connection, Trade trade, long receivedMs);

    /** Any other message, pings included. */
    void onAlive(int connection, long receivedMs);

    void onGap(int connection, Gap gap);

    void onConnection(ConnectionState state);
}

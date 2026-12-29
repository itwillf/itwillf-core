package com.itwillf.adapters.testing;

import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;

/** A local server that behaves like an exchange. */
public interface FakeExchange extends AutoCloseable {

    /** A new adapter, set to this server, with short timings. The caller closes it. */
    ExchangeAdapter adapter();

    /** Replaces the pair list. */
    void list(Instrument... pairs);

    /** Waits until a trade of this pair would reach an adapter, and count. */
    void awaitSubscribed(String symbol);

    /** Sends a trade, made now, to every connection subscribed to the pair. */
    void trade(String symbol, double price, double quantity, Side takerSide, long id);

    /** Leaves requests for candles without an answer from now on. */
    void holdCandles();

    /** Waits until candles were asked for. */
    void awaitCandleRequest();

    /** Sends the last trade of the pair again. */
    void repeatLast(String symbol);

    /** Ends the present connections without a close frame. New ones are accepted. */
    void cutConnections();

    /** The present connections stay open, but nothing more is sent on them. New ones work. */
    void goSilent();

    @Override
    void close();
}

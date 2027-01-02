package com.itwillf.adapters.common;

import com.itwillf.core.market.Candles;
import com.itwillf.core.market.Instrument;
import java.io.IOException;
import java.util.List;
import java.util.OptionalLong;

/** The part of an exchange's REST API that we use. Thread-safe. */
public interface MarketRest extends AutoCloseable {

    /** Every spot pair the exchange lists as trading, in its order. */
    List<Instrument> instruments() throws IOException, InterruptedException;

    /** As {@link com.itwillf.core.market.ExchangeAdapter#candles}. */
    Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException;

    /** As {@link com.itwillf.core.market.ExchangeAdapter#firstTradedMs}. */
    OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException;

    /** Ends the requests that are still running. */
    @Override
    void close();
}

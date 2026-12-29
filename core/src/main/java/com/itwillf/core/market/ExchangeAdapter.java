package com.itwillf.core.market;

import java.io.IOException;
import java.util.OptionalLong;

/** Feeds trades of one exchange to a {@link MarketListener}. */
public interface ExchangeAdapter extends AutoCloseable {

    /** "binance" */
    String exchange();

    /** Returns at once; retries for ever in the background. */
    void start(MarketListener listener);

    /**
     * Blocks, as long as the exchange's request limit asks. At most 1,000 minutes from fromMs, which
     * starts a minute; toMs is excluded. May be called from several threads at once, also before
     * {@link #start}.
     *
     * @throws IOException          if the request failed, a rate limit included; the caller may retry
     * @throws InterruptedException if interrupted, or if {@link #close} ended the wait
     */
    Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException;

    /**
     * The start of the first minute the pair ever traded; empty if it never did. Blocks and throws as
     * {@link #candles} does.
     */
    OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException;

    /** Ends the calls of {@link #candles} and {@link #firstTradedMs} that are still running. */
    @Override
    void close();
}

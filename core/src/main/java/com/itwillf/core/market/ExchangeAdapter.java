package com.itwillf.core.market;

/** Feeds trades of one exchange to a {@link MarketListener}. */
public interface ExchangeAdapter extends AutoCloseable {

    /** "binance" */
    String exchange();

    /** Returns at once; retries for ever in the background. */
    void start(MarketListener listener);

    @Override
    void close();
}

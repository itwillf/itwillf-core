package com.itwillf.adapters.bybit;

import com.itwillf.adapters.common.StreamingAdapter;

/** Every trade on every Bybit spot pair. */
public final class BybitAdapter extends StreamingAdapter {

    public BybitAdapter(BybitSettings settings) {
        super(new BybitProtocol(), new BybitRest(settings.rest(), settings.requestsPerMinute(),
                settings.knownStocks()),
                settings.streaming());
    }
}

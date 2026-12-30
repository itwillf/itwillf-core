package com.itwillf.adapters.binance;

import com.itwillf.adapters.common.StreamingAdapter;

/** Every trade on every Binance spot pair. */
public final class BinanceAdapter extends StreamingAdapter {

    public BinanceAdapter(BinanceSettings settings) {
        super(new BinanceProtocol(), new BinanceRest(settings.rest(), settings.weightPerMinute()),
                settings.streaming());
    }
}

package com.itwillf.adapters.bybit;

import com.itwillf.adapters.testing.ExchangeAdapterContract;
import com.itwillf.adapters.testing.FakeBybit;
import com.itwillf.adapters.testing.FakeExchange;
import com.itwillf.core.market.Bar;

class BybitContractTest extends ExchangeAdapterContract {

    @Override
    protected FakeExchange exchange() {
        return new FakeBybit();
    }

    /** Bybit's candles say neither who took nor how many trades there were. */
    @Override
    protected Bar asCandle(Bar traded) {
        double half = (traded.buyVolume() + traded.sellVolume()) / 2;
        return new Bar(traded.open(), traded.high(), traded.low(), traded.close(), half, half, 1);
    }
}

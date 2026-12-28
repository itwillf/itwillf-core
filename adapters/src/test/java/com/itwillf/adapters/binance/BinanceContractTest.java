package com.itwillf.adapters.binance;

import com.itwillf.adapters.testing.ExchangeAdapterContract;
import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.adapters.testing.FakeExchange;

class BinanceContractTest extends ExchangeAdapterContract {

    @Override
    protected FakeExchange exchange() {
        return new FakeBinance();
    }
}

package com.itwillf.core.market;

/** Prices and volumes in the quote currency. */
public record Bar(double open, double high, double low, double close,
                  double buyVolume, double sellVolume, int trades) {

    /** A second that is known, and in which nothing traded. */
    public static final Bar NONE = new Bar(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0);

    /** The bar of a single trade; its volume is price times quantity. */
    public static Bar of(Trade trade) {
        double volume = trade.price() * trade.quantity();
        boolean buy = trade.takerSide() == Side.BUY;
        return new Bar(trade.price(), trade.price(), trade.price(), trade.price(),
                buy ? volume : 0.0, buy ? 0.0 : volume, 1);
    }

    /** This bar followed by {@code later}: first open, last close, extremes and totals combined. */
    public Bar then(Bar later) {
        if (trades == 0) {
            return later;
        }
        if (later.trades == 0) {
            return this;
        }
        return new Bar(open, Math.max(high, later.high), Math.min(low, later.low), later.close,
                buyVolume + later.buyVolume, sellVolume + later.sellVolume,
                trades + later.trades);
    }
}

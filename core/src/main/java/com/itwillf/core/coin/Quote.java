package com.itwillf.core.coin;

/**
 * What a listing shows at one check.
 *
 * @param price       of one unit in dollars; NaN if unknown
 * @param lastTradeMs when it last traded
 */
public record Quote(double price, long lastTradeMs) {
}

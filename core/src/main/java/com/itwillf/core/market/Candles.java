package com.itwillf.core.market;

import java.util.SortedMap;

/** Finished minutes of one pair, by start. A minute that is absent was not traded on the exchange. */
public record Candles(Instrument pair, SortedMap<Long, Bar> minutes) {}

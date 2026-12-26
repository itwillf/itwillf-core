package com.itwillf.core.market;

/** Receives one-second bars. */
public interface BarSink {

    /** Called in order for each connection, without leaving out a second. */
    void closed(ClosedSecond second);

    /** A second already delivered was incomplete. Called at most once per pair and second. */
    void unknown(Instrument pair, long startMs);
}

package com.itwillf.core.market;

/** Receives one-second bars. */
public interface BarSink {

    /**
     * Called in order for each connection, without leaving out a second. After a connection's last
     * pair is dropped its seconds go on, with no pairs.
     */
    void closed(ClosedSecond second);

    /** A second already delivered was incomplete. Called at most once per pair and second. */
    void unknown(Instrument pair, long startMs);
}

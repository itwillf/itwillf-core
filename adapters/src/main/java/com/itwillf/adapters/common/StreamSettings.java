package com.itwillf.adapters.common;

import java.net.URI;
import java.time.Duration;

/**
 * Where an exchange's streams are and how their connections are timed.
 *
 * @param stream          address of the WebSocket streams
 * @param refresh         how often the pair list is read again
 * @param rotateAfter     age at which a connection is replaced, before the exchange closes it. Null:
 *                        never
 * @param overlap         how long the old and the new connection both run
 * @param silence         time after which a connection counts as dead if it does not open, is silent,
 *                        or leaves a request or a ping without an answer
 * @param quiet           time without a message after which an open connection is pinged
 * @param answer          how long nothing may come after that ping before the connection counts as dead
 * @param keepAlive       how often a connection is pinged however busy it is. Null: never
 * @param backoffMin      average delay before the first new attempt; it doubles with each failure
 * @param backoffMax      longest average delay, and how long a connection must last to start over
 * @param messageInterval least time between two messages sent on a connection
 */
public record StreamSettings(URI stream, int pairsPerConnection, Duration refresh, Duration rotateAfter,
        Duration overlap, Duration silence, Duration quiet, Duration answer, Duration keepAlive,
        Duration backoffMin, Duration backoffMax, Duration messageInterval) {}

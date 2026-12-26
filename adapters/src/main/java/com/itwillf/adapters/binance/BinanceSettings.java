package com.itwillf.adapters.binance;

import java.net.URI;
import java.time.Duration;

/**
 * Where Binance is and how the adapter times itself.
 *
 * @param rest            address of the REST API
 * @param stream          address of the WebSocket streams
 * @param refresh         how often the pair list is read again
 * @param rotateAfter     age at which a connection is replaced, before Binance closes it
 * @param overlap         how long the old and the new connection both run
 * @param silence         quiet time after which a connection counts as dead
 * @param backoffMin      average delay before the first new attempt; it doubles with each failure
 * @param backoffMax      longest average delay, and how long a connection must last to start over
 * @param messageInterval least time between two messages sent on a connection
 */
public record BinanceSettings(URI rest, URI stream, int pairsPerConnection, Duration refresh,
        Duration rotateAfter, Duration overlap, Duration silence, Duration backoffMin,
        Duration backoffMax, Duration messageInterval) {

    public static BinanceSettings defaults(URI rest, URI stream) {
        return new BinanceSettings(rest, stream, 400, Duration.ofSeconds(60), Duration.ofHours(23),
                Duration.ofSeconds(5), Duration.ofSeconds(45), Duration.ofSeconds(1), Duration.ofSeconds(60),
                Duration.ofMillis(300));
    }
}

package com.itwillf.adapters.binance;

import com.itwillf.adapters.common.StreamSettings;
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
 * @param silence         time after which a connection counts as dead if it does not open, is silent,
 *                        or leaves a request or a ping without an answer
 * @param quiet           time without a message after which an open connection is pinged
 * @param answer          how long nothing may come after that ping before the connection counts as dead
 * @param backoffMin      average delay before the first new attempt; it doubles with each failure
 * @param backoffMax      longest average delay, and how long a connection must last to start over
 * @param messageInterval least time between two messages sent on a connection
 * @param weightPerMinute most request weight the REST API is asked for in a minute
 */
public record BinanceSettings(URI rest, URI stream, int pairsPerConnection, Duration refresh,
        Duration rotateAfter, Duration overlap, Duration silence, Duration quiet, Duration answer,
        Duration backoffMin, Duration backoffMax, Duration messageInterval, int weightPerMinute) {

    public static BinanceSettings defaults(URI rest, URI stream) {
        return new BinanceSettings(rest, stream, 400, Duration.ofSeconds(60), Duration.ofHours(23),
                Duration.ofSeconds(5), Duration.ofSeconds(45), Duration.ofSeconds(5), Duration.ofSeconds(10),
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofMillis(300),
                3_000); // Half of Binance's limit of 6,000.
    }

    StreamSettings streaming() {
        return new StreamSettings(stream, pairsPerConnection, refresh, rotateAfter, overlap, silence, quiet,
                answer, null, backoffMin, backoffMax, messageInterval);
    }
}

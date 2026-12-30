package com.itwillf.adapters.bybit;

import com.itwillf.adapters.common.StreamSettings;
import java.net.URI;
import java.time.Duration;

/**
 * Where Bybit is and how the adapter times itself. It never replaces a connection that works,
 * because Bybit does not close one for its age.
 *
 * @param rest              address of the REST API
 * @param stream            address of the WebSocket streams
 * @param refresh           how often the pair list is read again
 * @param overlap           how long the old and the new connection both run
 * @param silence           time after which a connection counts as dead if it does not open, is silent,
 *                          or leaves a request or a ping without an answer
 * @param quiet             time without a message after which an open connection is pinged
 * @param answer            how long nothing may come after that ping before the connection counts as dead
 * @param keepAlive         how often a connection is pinged however busy it is
 * @param backoffMin        average delay before the first new attempt; it doubles with each failure
 * @param backoffMax        longest average delay, and how long a connection must last to start over
 * @param messageInterval   least time between two messages sent on a connection
 * @param requestsPerMinute most requests the REST API is sent in a minute
 */
public record BybitSettings(URI rest, URI stream, int pairsPerConnection, Duration refresh, Duration overlap,
        Duration silence, Duration quiet, Duration answer, Duration keepAlive, Duration backoffMin,
        Duration backoffMax, Duration messageInterval, int requestsPerMinute) {

    public static BybitSettings defaults(URI rest, URI stream) {
        return new BybitSettings(rest, stream, 400, Duration.ofSeconds(60), Duration.ofSeconds(5),
                Duration.ofSeconds(45), Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofMillis(100),
                1_200); // A sixth of Bybit's limit of 600 in 5 s.
    }

    StreamSettings streaming() {
        return new StreamSettings(stream, pairsPerConnection, refresh, null, overlap, silence, quiet, answer,
                keepAlive, backoffMin, backoffMax, messageInterval);
    }
}

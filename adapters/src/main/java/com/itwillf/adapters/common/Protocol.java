package com.itwillf.adapters.common;

import java.io.IOException;
import java.net.URI;
import java.util.List;

/** What an exchange's trade streams look like. Thread-safe. */
public interface Protocol {

    /** "binance". Also the start of its threads' names. */
    String exchange();

    /** Where to connect, given the address of the exchange's streams. */
    URI endpoint(URI stream);

    /**
     * @throws IOException if the text makes no sense. Without consecutive ids that counts as a loss
     *                     for every pair of the connection, unless it is an
     *                     {@link UnreadableMessageException} that names one
     */
    StreamMessage parse(String text) throws IOException;

    /** A request to start the trade streams of these pairs. */
    String subscribe(long id, List<String> symbols);

    /** A request to stop the trade streams of these pairs. */
    String unsubscribe(long id, List<String> symbols);

    /** A request for a {@link StreamMessage.Pong}. Null to send a WebSocket ping instead. */
    String ping(long token);

    /** The most pairs that one request may name. */
    int pairsPerRequest();

    /** Whether each trade of a pair has the id after the one before, so that a jump shows a loss. */
    boolean consecutiveIds();
}

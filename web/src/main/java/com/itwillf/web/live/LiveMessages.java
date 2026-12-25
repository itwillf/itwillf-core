package com.itwillf.web.live;

import com.itwillf.store.StoredEvent;
import java.time.Instant;
import java.util.stream.Collectors;

/**
 * The JSON sent to the page. Stored bodies are put in as they are, never parsed, so that what a
 * newer scanner writes passes through.
 */
final class LiveMessages {

    private LiveMessages() {
    }

    static String reply(EventsReply reply) {
        return reply.events().stream()
                .map(StoredEvent::json)
                .collect(Collectors.joining(",",
                        "{\"revision\":" + reply.revision() + ",\"reset\":" + reply.reset() + ",\"events\":[",
                        "]}"));
    }

    static String hello(long revision, String statusJson) {
        return "{\"type\":\"hello\",\"revision\":" + revision + ",\"status\":" + statusJson + "}";
    }

    static String event(StoredEvent event) {
        return "{\"type\":\"event\",\"event\":" + event.json() + "}";
    }

    static String status(String statusJson) {
        return "{\"type\":\"status\",\"status\":" + statusJson + "}";
    }

    /** The scanner's record, null before its first heartbeat, with the server's clock beside it. */
    static String statusBody(Instant serverTime, String scannerJson) {
        return "{\"serverTime\":\"" + serverTime + "\",\"scanner\":" + scannerJson + "}";
    }
}

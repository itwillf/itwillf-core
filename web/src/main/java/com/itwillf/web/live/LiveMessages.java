package com.itwillf.web.live;

import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.PageEvent;
import java.time.Instant;
import java.util.stream.Collectors;

/**
 * The JSON sent to the page. The events' bodies are put in as they are, never parsed, so that what a
 * newer scanner writes passes through.
 */
final class LiveMessages {

    private LiveMessages() {
    }

    static String reply(Changes reply) {
        return reply.events().stream()
                .map(PageEvent::json)
                .collect(Collectors.joining(",",
                        "{\"revision\":" + reply.revision() + ",\"reset\":" + reply.reset() + ",\"events\":[",
                        "]}"));
    }

    static String hello(long revision, String statusJson) {
        return "{\"type\":\"hello\",\"revision\":" + revision + ",\"status\":" + statusJson + "}";
    }

    static String event(PageEvent event) {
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

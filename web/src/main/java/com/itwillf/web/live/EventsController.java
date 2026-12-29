package com.itwillf.web.live;

import com.itwillf.core.feed.Changes;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/events}: the latest events, or what changed after a revision. */
@RestController
class EventsController {

    private static final int MAX_LIMIT = 50;

    private final EventFeed feed;

    EventsController(EventFeed feed) {
        this.feed = feed;
    }

    @GetMapping(path = "/api/events", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> events(
            @RequestParam(defaultValue = "" + MAX_LIMIT) int limit,
            @RequestParam(required = false) Long sinceRevision) {
        if (limit < 1 || limit > MAX_LIMIT || sinceRevision != null && sinceRevision < 0) {
            return ResponseEntity.badRequest().build();
        }
        if (!feed.loaded()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Changes reply = sinceRevision == null ? feed.latest(limit) : feed.since(sinceRevision);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=1")
                .body(LiveMessages.reply(reply));
    }
}

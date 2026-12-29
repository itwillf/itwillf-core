package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.PageEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LiveMessagesTest {

    // Spacing and unknown fields show that stored bodies are passed on untouched.
    private static final PageEvent EVENT =
            new PageEvent(UUID.randomUUID(), 4, Instant.EPOCH, true, "{\"new\": \"field\"}");
    private static final String STATUS = "{\"serverTime\":\"2026-01-01T00:00:00Z\",\"scanner\":null}";

    @Test
    void buildsMessagesAroundStoredBodies() {
        assertThat(LiveMessages.reply(new Changes(5, true, List.of(EVENT, EVENT))))
                .isEqualTo("{\"revision\":5,\"reset\":true,\"events\":[{\"new\": \"field\"},{\"new\": \"field\"}]}");
        assertThat(LiveMessages.reply(new Changes(0, false, List.of())))
                .isEqualTo("{\"revision\":0,\"reset\":false,\"events\":[]}");
        assertThat(LiveMessages.hello(5, STATUS))
                .isEqualTo("{\"type\":\"hello\",\"revision\":5,\"status\":" + STATUS + "}");
        assertThat(LiveMessages.event(EVENT))
                .isEqualTo("{\"type\":\"event\",\"event\":{\"new\": \"field\"}}");
        assertThat(LiveMessages.status(STATUS))
                .isEqualTo("{\"type\":\"status\",\"status\":" + STATUS + "}");
    }
}

package com.itwillf.core.feed;

import java.util.List;

/** Events as of {@code revision}. With {@code reset}, they replace what the caller has. */
public record Changes(long revision, boolean reset, List<PageEvent> events) {
    public Changes {
        events = List.copyOf(events);
    }
}

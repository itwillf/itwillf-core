package com.itwillf.core.event;

import static java.util.Objects.requireNonNull;

/** An event as the page shows it, with what is needed to go on with it. */
public record TrackedEvent(Event event, EventMemory memory) {

    public TrackedEvent {
        requireNonNull(event, "event");
        requireNonNull(memory, "memory");
    }
}

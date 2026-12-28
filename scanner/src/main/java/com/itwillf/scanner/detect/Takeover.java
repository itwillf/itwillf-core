package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.Publisher;
import com.itwillf.store.StalePublisherException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Which of two scanners publishes: the one that claimed the store last. The one that was replaced
 * claims it again if the other falls silent. A lock will replace this in build step 5.
 */
public final class Takeover {

    private static final Logger log = LoggerFactory.getLogger(Takeover.class);

    private static final Duration SILENCE = Duration.ofMinutes(2);
    /** Events that ended within this time may still go on. */
    private static final Duration RESUMABLE = Duration.ofHours(1);

    private final String exchange;
    private final EventStore store;
    private final Clock clock;

    /** Null before the start, and while another scanner publishes. */
    private volatile Publisher publisher;
    /** When this scanner found itself replaced. Null if it is not. Used by the publishing thread. */
    private Instant replacedAt;

    public Takeover(String exchange, EventStore store, Clock clock) {
        this.exchange = requireNonNull(exchange, "exchange");
        this.store = requireNonNull(store, "store");
        this.clock = requireNonNull(clock, "clock");
    }

    /**
     * Claims the store and returns the events to go on with. Claims first, so that nothing the
     * other scanner still changes is lost. To be called once; again only if it failed.
     */
    List<TrackedEvent> start() {
        Publisher claimed = store.claim();
        List<TrackedEvent> events = store.resumable(exchange, clock.instant().minus(RESUMABLE));
        Set<UUID> known = new HashSet<>();
        events.forEach(tracked -> known.add(tracked.event().id()));
        endLost(claimed, known);
        publisher = claimed;
        log.info("Publishing as number {}, going on with {} events", claimed.number(), events.size());
        return events;
    }

    boolean isPublishing() {
        return publisher != null;
    }

    boolean isReplaced() {
        return replacedAt != null;
    }

    /** Returns false if nothing was written because another scanner publishes. */
    boolean write(Consumer<Publisher> work) {
        Publisher current = publisher;
        if (current == null) {
            return false;
        }
        try {
            work.accept(current);
            return true;
        } catch (StalePublisherException e) {
            log.info("A newer scanner has taken over; number {} stops publishing", current.number());
            replacedAt = clock.instant();
            publisher = null;
            return false;
        }
    }

    /**
     * Claims the store again if the scanner that replaced this one has been silent for too long.
     *
     * @param known the events that this scanner still goes on with
     */
    void takeBackIfSilent(Set<UUID> known) {
        Instant heardAt = store.statusJson()
                .map(json -> EventJson.mapper().readValue(json, ScannerStatus.class).heartbeatAt())
                .orElse(replacedAt);
        if (heardAt.isBefore(replacedAt)) {
            // An older one, so the new scanner has yet to send its first.
            heardAt = replacedAt;
        }
        if (Duration.between(heardAt, clock.instant()).compareTo(SILENCE) <= 0) {
            return;
        }
        Publisher claimed = store.claim();
        endLost(claimed, known);
        replacedAt = null;
        publisher = claimed;
        log.warn("The newer scanner has been silent since {}; publishing again as number {}",
                heardAt, claimed.number());
    }

    private void endLost(Publisher claimed, Set<UUID> known) {
        int ended = claimed.endLost(exchange, known, clock.instant());
        if (ended > 0) {
            log.warn("Ended {} open events that nobody can go on with", ended);
        }
    }
}

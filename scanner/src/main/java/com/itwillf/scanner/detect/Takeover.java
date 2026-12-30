package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.Event;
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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;

/**
 * Which of two scanners publishes: the one that claimed the store last. The one that was replaced
 * claims it again if the other falls silent. A lock will replace this in build step 5.
 */
public final class Takeover {

    private static final Logger log = LoggerFactory.getLogger(Takeover.class);

    private static final Duration SILENCE = Duration.ofMinutes(2);
    /** After a longer pause nobody knows what became of the open events. The spec's, 7.4. */
    private static final Duration MAX_PAUSE = Duration.ofMinutes(5);
    /** Events that ended within this time may still go on. */
    private static final Duration RESUMABLE = Duration.ofHours(1);

    private final EventStore store;
    private final Set<String> exchanges;
    private final Clock clock;

    /** Null before the start, and while another scanner publishes. */
    private volatile Publisher publisher;
    /** When this scanner found itself replaced. Null if it is not. Used by the publishing thread. */
    private Instant replacedAt;

    /** @param exchanges those that this scanner watches */
    public Takeover(EventStore store, Set<String> exchanges, Clock clock) {
        this.store = requireNonNull(store, "store");
        this.exchanges = Set.copyOf(exchanges);
        this.clock = requireNonNull(clock, "clock");
    }

    /**
     * Claims the store and returns what to go on with. Claims first, so that nothing the other
     * scanner still changes is lost. To be called once; again only if it failed.
     *
     * <p>If nothing was published for more than 5 minutes, open events end, and in any case those that
     * are on none of this scanner's exchanges. Those that are over are returned all the same: whether
     * they may reopen depends on when they ended.
     */
    Resumed start() {
        Publisher claimed = store.claim();
        // Another scanner's: this one sends none before the end of this method. Compared with the
        // time now, so that all the time that this one took to get here counts.
        Optional<Instant> heardAt = readableHeartbeat();
        Instant now = clock.instant();
        boolean goesOn = heardAt.isPresent() && Duration.between(heardAt.get(), now).compareTo(MAX_PAUSE) <= 0;
        List<TrackedEvent> events = store.resumable(now.minus(RESUMABLE)).stream()
                .filter(tracked -> goesOn && isWatched(tracked.event())
                        || tracked.event().endReason() != null)
                .toList();
        Set<UUID> known = new HashSet<>();
        events.forEach(tracked -> known.add(tracked.event().id()));
        List<CoinLink> links = store.coinLinks();
        endLost(claimed, known);
        publisher = claimed;
        log.info("Publishing as number {}, going on with {} events; the last heartbeat was {}",
                claimed.number(), events.size(), heardAt.map(at -> "at " + at).orElse("never"));
        return new Resumed(events, links);
    }

    /** The detection drops the others, so nobody would ever end them. */
    private boolean isWatched(Event event) {
        return event.venues().stream().anyMatch(venue -> exchanges.contains(venue.exchange()));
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
        Instant heardAt = lastHeartbeat().orElse(replacedAt);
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

    /** Empty also if this version cannot read it, which must not keep the scanner from starting. */
    private Optional<Instant> readableHeartbeat() {
        try {
            return lastHeartbeat();
        } catch (JacksonException e) {
            log.warn("Cannot read the last heartbeat: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<Instant> lastHeartbeat() {
        return store.statusJson()
                .map(json -> EventJson.mapper().readValue(json, ScannerStatus.class).heartbeatAt());
    }

    private void endLost(Publisher claimed, Set<UUID> known) {
        int ended = claimed.endLost(known, clock.instant());
        if (ended > 0) {
            log.warn("Ended {} open events that nobody can go on with", ended);
        }
    }
}

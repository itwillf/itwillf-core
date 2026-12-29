package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.EventLog;
import com.itwillf.core.feed.FeedLine;
import com.itwillf.core.feed.PageEvent;
import com.itwillf.store.EventStore;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;

/**
 * What the web machines are sent: the stored events and the last heartbeat, held in memory and read
 * again after each change. Read from the database even though this scanner wrote most of it, so that
 * one that does not publish yet, or no more, sends the same.
 */
public final class PageFeed {

    private static final Logger log = LoggerFactory.getLogger(PageFeed.class);

    private static final int BATCH_SIZE = 500;
    /** How far back changes are read at the start, for web machines that missed only a few. */
    private static final int LOOK_BACK = 200;
    /** How long to wait for a revision that another scanner has already sent. */
    private static final Duration CATCH_UP = Duration.ofSeconds(3);

    /** Where one web machine is. {@code revision} is negative if it has nothing. */
    record Position(long revision, long version) {
    }

    /** A line to send, and where the web machine is then. */
    record Next(String line, Position position) {
    }

    private final EventStore store;
    private final EventLog events = new EventLog();

    // Guarded by this.
    private String scannerJson;
    /** Counts what has changed here, events and status. */
    private long version;
    private boolean closed;

    public PageFeed(EventStore store) {
        this.store = requireNonNull(store, "store");
    }

    /** Takes in what is new in the database. For one thread at a time. */
    void read() {
        long current = store.currentRevision();
        if (!events.isLoaded() || current < events.revision()) {
            if (events.isLoaded()) {
                log.warn("The revision went back from {} to {}, starting again", events.revision(), current);
            }
            long completeAfter = Math.max(0, current - LOOK_BACK);
            // What another scanner publishes in between is read again as a change.
            List<PageEvent> changed = store.changedAfter(completeAfter, LOOK_BACK).stream()
                    .filter(event -> event.revision() <= current).toList();
            List<PageEvent> all = Stream.concat(store.latest(EventLog.NEWEST).stream(), changed.stream())
                    .collect(Collectors.toMap(PageEvent::id, event -> event, PageFeed::newer))
                    .values().stream().toList();
            String status = store.statusJson().orElse(null);
            change(() -> events.load(current, completeAfter, all), status);
            return;
        }
        while (current > events.revision()) {
            List<PageEvent> changed = store.changedAfter(events.revision(), BATCH_SIZE);
            // The last may be newer than the revision read above. An event that is gone leaves none.
            long upTo = changed.size() == BATCH_SIZE ? changed.getLast().revision()
                    : Math.max(current, changed.isEmpty() ? 0 : changed.getLast().revision());
            change(() -> events.add(upTo, changed), scannerJson());
        }
        String status = store.statusJson().orElse(null);
        if (!Objects.equals(status, scannerJson())) {
            change(() -> { }, status);
        }
    }

    private static PageEvent newer(PageEvent a, PageEvent b) {
        return a.revision() >= b.revision() ? a : b;
    }

    private synchronized String scannerJson() {
        return scannerJson;
    }

    private synchronized void change(Runnable work, String status) {
        work.run();
        scannerJson = status;
        version++;
        notifyAll();
    }

    synchronized boolean isReady() {
        return events.isLoaded() && !closed;
    }

    /** Where a web machine is that has everything up to this revision. Negative if it has nothing. */
    synchronized Position from(long revision) throws InterruptedException {
        long deadline = System.nanoTime() + CATCH_UP.toNanos();
        while (!closed && revision > events.revision() && await(deadline)) {
            // The scanner before this one had sent it.
        }
        return new Position(revision, -1);
    }

    /**
     * Waits until there is something new, or for {@code patience}. Null once this is closed.
     */
    synchronized Next next(Position position, Duration patience) throws InterruptedException {
        long deadline = System.nanoTime() + patience.toNanos();
        while (!closed && version == position.version() && await(deadline)) {
            // Woken for nothing.
        }
        if (closed) {
            return null;
        }
        Changes changes = events.since(position.revision(), Integer.MAX_VALUE);
        if (changes == null) {
            changes = events.all();
        }
        return new Next(FeedLine.write(changes, events.completeAfter(), scannerJson),
                new Position(changes.revision(), version));
    }

    /** Returns false if the time is up. */
    private boolean await(long deadline) throws InterruptedException {
        long leftMs = Math.ceilDiv(deadline - System.nanoTime(), 1_000_000);
        if (leftMs <= 0) {
            return false;
        }
        wait(leftMs);
        return true;
    }

    /** Ends what is being sent, before the web server stops, which waits for the answers to end. */
    @EventListener(ContextClosedEvent.class)
    synchronized void close() {
        closed = true;
        notifyAll();
    }
}

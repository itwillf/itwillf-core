package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.StoreException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Publishes events, joined coins and heartbeats on a thread of its own. Holds the newest state of
 * each event that changed, so that an outage of the database costs memory for events, not for their
 * changes. Also keeps the page feed up to date, from the database, so that the page shows only what
 * is stored.
 */
public final class EventPublisher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);

    private static final long INTERVAL_MS = 200;
    private static final long RETRY_MS = 1_000;
    /** How soon to look again for the first heartbeat. */
    private static final long FIRST_BEAT_MS = 200;
    private static final Duration BEAT_INTERVAL = Duration.ofSeconds(10);
    /** In one transaction. */
    private static final int MAX_BATCH = 200;
    /** Of the joined coins that wait. More than two exchanges can have in common. */
    private static final int MAX_LINKS = 10_000;
    /** Stored in a row, each in a transaction of its own, before it is the turn of the events again. */
    private static final int MAX_LINK_BATCH = 20;
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(3);

    /** How often a scanner that does not publish looks at what the other one does. */
    private static final long FOLLOW_MS = 1_000;

    private final Takeover takeover;
    private final PageFeed feed;
    private final long beatMs;

    // Used by the publishing thread only.
    private Supplier<Optional<ScannerStatus>> heartbeat;
    private long nextBeatAt = System.nanoTime();
    private final Outage publishing = new Outage("Cannot publish events", "Publishing events again");
    private final Outage linking = new Outage("Cannot store which coins are the same",
            "Storing which coins are the same again");
    private final Outage beating = new Outage("Cannot send heartbeats", "Sending heartbeats again");
    private final Outage feeding = new Outage("Cannot read the events for the page", "Reading the events for the page again");
    /** Whether anything was written that the feed has not read. */
    private boolean wrote;
    private long feedReadAt = System.nanoTime() - FOLLOW_MS * 1_000_000;
    /** The events whose newest state was dropped, so that each is logged once. */
    private final Set<UUID> unwritable = new HashSet<>();

    // Guarded by lock.
    private final Object lock = new Object();
    private final Map<UUID, TrackedEvent> waiting = new LinkedHashMap<>();
    /** Joined coins that are not stored, or were joined before it was known what is. */
    private final Map<LinkKey, CoinLink> links = new LinkedHashMap<>();
    /** Whether there were too many of them, so that it is logged once. */
    private boolean droppedLinks;
    /** The events that are not over, published or not. */
    private final Map<UUID, Level> open = new HashMap<>();
    private Thread thread;
    private boolean closing;

    /** What the store has once. */
    private record LinkKey(String ticker, String exchange, String otherExchange) {

        static LinkKey of(CoinLink link) {
            return new LinkKey(link.ticker(), link.exchange(), link.otherExchange());
        }
    }

    public EventPublisher(Takeover takeover, PageFeed feed) {
        this(takeover, feed, BEAT_INTERVAL);
    }

    EventPublisher(Takeover takeover, PageFeed feed, Duration beatInterval) {
        this.takeover = requireNonNull(takeover, "takeover");
        this.feed = requireNonNull(feed, "feed");
        beatMs = beatInterval.toMillis();
    }

    /** @param heartbeat asked every 10 s, and more often until it has something to say */
    public void start(Supplier<Optional<ScannerStatus>> heartbeat) {
        synchronized (lock) {
            if (thread != null || closing) {
                throw new IllegalStateException("already started or closed");
            }
            this.heartbeat = requireNonNull(heartbeat, "heartbeat");
            thread = Thread.ofPlatform().name("event-publisher").daemon().start(this::run);
        }
    }

    /** Publishes from now on. Returns what is stored to go on with. */
    public Resumed begin() {
        Resumed resumed = takeover.start();
        synchronized (lock) {
            resumed.events().stream().map(TrackedEvent::event).filter(event -> event.endReason() == null)
                    .forEach(event -> open.put(event.id(), event.level()));
        }
        return resumed;
    }

    /**
     * Never waits for the database. May be called before {@link #begin}: it is held until then. Storing
     * one that is stored already changes nothing.
     */
    public void joined(CoinLink link) {
        boolean isNew = false;
        boolean isFirstDropped = false;
        synchronized (lock) {
            LinkKey key = LinkKey.of(link);
            if (links.size() < MAX_LINKS) {
                isNew = links.putIfAbsent(key, link) == null;
            } else if (!links.containsKey(key)) {
                isFirstDropped = !droppedLinks;
                droppedLinks = true;
            }
            lock.notifyAll();
        }
        if (isFirstDropped) {
            // Prices decide again after the next start.
            log.warn("Too many joined coins wait to be stored; going on without those above {}", MAX_LINKS);
        }
        if (isNew) {
            log.info("{} is the same coin on {} and {}", Failures.printable(link.ticker()), link.exchange(),
                    link.otherExchange());
        }
    }

    /** Never waits for the database. */
    public void changed(TrackedEvent tracked) {
        Event event = tracked.event();
        String news;
        synchronized (lock) {
            news = news(event);
            waiting.put(event.id(), tracked);
            lock.notifyAll();
        }
        if (news != null) {
            log.info("Event {} on {} {}", event.id(), Failures.printable(event.coin()), news);
        }
    }

    /** What is worth a line in the log, or null. */
    private String news(Event event) {
        if (event.endReason() != null) {
            return open.remove(event.id()) == null ? null : "ended: " + event.endReason();
        }
        Level before = open.put(event.id(), event.level());
        if (before == null) {
            return "opened: " + event.direction() + ", " + event.level();
        }
        return before == event.level() ? null : "is now an alert";
    }

    /** How many events have a state that is not published. */
    public int waiting() {
        synchronized (lock) {
            return waiting.size();
        }
    }

    boolean isPublishing() {
        return takeover.isPublishing();
    }

    // The publishing thread

    private void run() {
        try {
            while (awaitWork()) {
                // Each on its own: what is wrong with one must not hold up the other.
                boolean published = attempt(this::publish, publishing);
                boolean linked = attempt(this::storeLinks, linking);
                boolean beaten = attempt(this::beatIfDue, beating);
                boolean fed = attempt(this::feedIfDue, feeding);
                Thread.sleep(published && linked && beaten && fed ? INTERVAL_MS : RETRY_MS);
            }
        } catch (InterruptedException e) {
            // Closed, and out of time.
        }
    }

    /** Returns whether it did not fail. The work returns whether it wrote anything. */
    private static boolean attempt(BooleanSupplier work, Outage outage) {
        try {
            if (work.getAsBoolean()) {
                outage.over();
            }
            return true;
        } catch (StoreException e) {
            outage.failed(e);
        } catch (RuntimeException | Error e) {
            log.error("Could not publish", e);
        }
        return false;
    }

    /** Returns false once it is closed and nothing is left to publish. */
    private boolean awaitWork() throws InterruptedException {
        synchronized (lock) {
            while (true) {
                boolean publishable = takeover.isPublishing() && (!waiting.isEmpty() || !links.isEmpty());
                if (closing || publishable) {
                    return publishable;
                }
                if (wrote) {
                    return true; // the feed could not be read
                }
                long beatInMs = Math.ceilDiv(nextBeatAt - System.nanoTime(), 1_000_000);
                if (beatInMs <= 0) {
                    return true;
                }
                lock.wait(beatInMs);
            }
        }
    }

    /** Returns whether anything was written. */
    private boolean publish() {
        List<TrackedEvent> batch;
        synchronized (lock) {
            batch = waiting.values().stream().limit(MAX_BATCH).toList();
        }
        if (batch.isEmpty()) {
            return false;
        }
        try {
            return publish(batch);
        } catch (RuntimeException e) {
            if (isOutage(e)) {
                throw e;
            }
        }
        // One of them cannot be written, now or later. The others can.
        boolean written = false;
        for (TrackedEvent tracked : batch) {
            UUID id = tracked.event().id();
            try {
                if (!publish(List.of(tracked))) {
                    return false;
                }
                written = true;
                unwritable.remove(id);
            } catch (RuntimeException e) {
                if (isOutage(e)) {
                    throw e;
                }
                published(List.of(tracked));
                if (unwritable.add(id)) {
                    log.warn("Cannot store event {}, going on without it: {}", id, Failures.describe(e));
                }
            }
        }
        return written;
    }

    private boolean publish(List<TrackedEvent> batch) {
        boolean written = takeover.write(publisher -> publisher.publishTracked(batch));
        if (written) {
            wrote = true;
            published(batch);
        }
        return written;
    }

    /** Returns whether any was written. */
    private boolean storeLinks() {
        List<CoinLink> batch;
        synchronized (lock) {
            batch = links.values().stream().limit(MAX_LINK_BATCH).toList();
        }
        boolean written = false;
        for (CoinLink link : batch) {
            try {
                if (!takeover.write(publisher -> publisher.link(link))) {
                    return written;
                }
                written = true;
            } catch (RuntimeException e) {
                if (isOutage(e)) {
                    throw e;
                }
                // It would fail again. Without it, prices decide again after the next start.
                log.warn("Cannot store that {} is one coin, going on without it: {}",
                        Failures.printable(link.ticker()), Failures.describe(e));
            }
            synchronized (lock) {
                links.remove(LinkKey.of(link));
            }
        }
        return written;
    }

    private static boolean isOutage(RuntimeException failure) {
        return failure instanceof StoreException store && Failures.isOutage(store);
    }

    private void published(List<TrackedEvent> batch) {
        synchronized (lock) {
            for (TrackedEvent tracked : batch) {
                // Unless it changed again in the meantime.
                waiting.computeIfPresent(tracked.event().id(),
                        (id, newest) -> newest == tracked ? null : newest);
            }
        }
    }

    /** A failure that is no outage waits for the next time, because it may well come again. */
    private boolean beatIfDue() {
        if (System.nanoTime() - nextBeatAt < 0) {
            return false;
        }
        try {
            return beat();
        } catch (RuntimeException | Error e) {
            if (!(e instanceof RuntimeException failure && isOutage(failure))) {
                nextBeatAt = System.nanoTime() + beatMs * 1_000_000;
            }
            throw e;
        }
    }

    /** A heartbeat, or a look at the scanner that took over. Returns whether it was written. */
    private boolean beat() {
        long nextMs = beatMs;
        boolean written = false;
        if (takeover.isReplaced()) {
            takeover.takeBackIfSilent(known());
            nextMs = Math.min(FOLLOW_MS, beatMs);
        } else {
            Optional<ScannerStatus> status = takeover.isPublishing() ? heartbeat.get() : Optional.empty();
            if (status.isPresent()) {
                written = takeover.write(publisher -> publisher.heartbeat(status.get()));
                wrote |= written;
            } else {
                nextMs = Math.min(FIRST_BEAT_MS, beatMs);
            }
        }
        nextBeatAt = System.nanoTime() + nextMs * 1_000_000;
        return written;
    }

    /** At once after this scanner wrote something, else every second. Returns whether it was read. */
    private boolean feedIfDue() {
        if (!wrote && System.nanoTime() - feedReadAt < FOLLOW_MS * 1_000_000) {
            return false;
        }
        feed.read();
        wrote = false;
        feedReadAt = System.nanoTime();
        return true;
    }

    /** The events that this scanner goes on with, or has yet to publish the end of. */
    private Set<UUID> known() {
        synchronized (lock) {
            Set<UUID> known = new HashSet<>(open.keySet());
            known.addAll(waiting.keySet());
            return known;
        }
    }

    /** Of one kind of work. A line in the log when it begins and one when it is over. */
    private static final class Outage {

        private final String bad;
        private final String good;
        private boolean failing;

        Outage(String bad, String good) {
            this.bad = bad;
            this.good = good;
        }

        void failed(StoreException e) {
            if (!failing) {
                failing = true;
                log.warn("{}, retrying every {} ms: {}", bad, RETRY_MS, Failures.describe(e));
            }
        }

        void over() {
            if (failing) {
                failing = false;
                log.info(good);
            }
        }
    }

    /** Takes up to 3 s for what is left. */
    @Override
    public void close() {
        Thread running;
        synchronized (lock) {
            if (closing) {
                return;
            }
            closing = true;
            lock.notifyAll();
            running = thread;
        }
        if (running == null) {
            return;
        }
        try {
            if (running.join(CLOSE_LIMIT)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        running.interrupt();
        int linksLeft;
        synchronized (lock) {
            linksLeft = links.size();
        }
        log.warn("Closing with {} events not published and {} joined coins not stored", waiting(), linksLeft);
    }
}

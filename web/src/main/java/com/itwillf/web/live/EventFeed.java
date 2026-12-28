package com.itwillf.web.live;

import com.itwillf.store.ChangeListener;
import com.itwillf.store.EventStore;
import com.itwillf.store.StoreException;
import com.itwillf.store.StoredEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Follows the store's revision: keeps the latest events and the scanner status in memory and
 * tells listeners what changed. One thread does all the following and calls the listeners; the
 * other methods are safe from any thread.
 */
final class EventFeed implements SmartLifecycle {

    /** Called on the feed's thread, so it must not block. */
    interface Listener {
        void event(StoredEvent event);

        void status(String statusJson);

        /** The revision went backwards, as after restoring a backup: what was sent no longer holds. */
        void restarted();
    }

    private static final Logger log = LoggerFactory.getLogger(EventFeed.class);

    /** How often the store is read even without a notification. */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(5);
    /** How often the status is announced even if the scanner's record is unchanged. */
    private static final Duration STATUS_INTERVAL = Duration.ofSeconds(10);
    private static final Duration RETRY_PAUSE = Duration.ofSeconds(1);

    private static final int PAGE_SIZE = 50;
    private static final int BATCH_SIZE = 500;
    /** More changes than this and a caller is better off with the latest list. */
    private static final int CATCH_UP_LIMIT = 200;

    /** What readers see: replaced as a whole, never changed. */
    private record Snapshot(long revision, List<StoredEvent> latest, String scannerJson) {
        Snapshot {
            latest = List.copyOf(latest);
        }
    }

    private final EventStore store;
    private final Supplier<ChangeListener> changeListeners;
    private final Duration pollInterval;
    private final Duration statusInterval;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile Snapshot snapshot;
    /** Set while the feed's thread cannot read the store. */
    private volatile boolean readFailing;

    // Written by the feed's thread only.
    private String announcedScannerJson;
    private long statusAnnouncedAt;

    // Guarded by this. The feed's thread reads changes without it, to learn that it should end.
    private Thread thread;
    private volatile ChangeListener changes;

    EventFeed(EventStore store, Supplier<ChangeListener> changeListeners) {
        this(store, changeListeners, POLL_INTERVAL, STATUS_INTERVAL);
    }

    EventFeed(EventStore store, Supplier<ChangeListener> changeListeners,
              Duration pollInterval, Duration statusInterval) {
        this.store = store;
        this.changeListeners = changeListeners;
        this.pollInterval = pollInterval;
        this.statusInterval = statusInterval;
    }

    void addListener(Listener listener) {
        listeners.add(listener);
    }

    /** False until the store has been read once. */
    boolean loaded() {
        return snapshot != null;
    }

    long revision() {
        Snapshot current = snapshot;
        return current == null ? 0 : current.revision();
    }

    /** The newest events from memory, at most 50. */
    EventsReply latest(int limit) {
        Snapshot current = snapshot;
        return current == null
                ? new EventsReply(0, false, List.of())
                : new EventsReply(current.revision(), false, first(current.latest(), limit));
    }

    /**
     * What changed after {@code revision}. A reset, carrying the latest list, if that is more than
     * 200 events or the caller is ahead of the database. Read from the database, not from memory,
     * because the caller may have come from a machine that was slightly ahead of this one.
     * While the database cannot be read, answered from memory.
     */
    EventsReply since(long revision) {
        Snapshot known = snapshot;
        if (readFailing && known != null) {
            // At once: a request waiting for a connection holds its thread, and enough of them
            // leave none to answer the health check.
            return fromMemory(known, revision);
        }
        try {
            long current = store.currentRevision();
            if (revision <= current) {
                List<StoredEvent> changed = store.changedAfter(revision, CATCH_UP_LIMIT + 1);
                if (changed.size() <= CATCH_UP_LIMIT) {
                    // Some may have been published since the revision was read.
                    long upTo = changed.isEmpty() ? current : Math.max(current, changed.getLast().revision());
                    return new EventsReply(upTo, false, changed);
                }
            }
            return new EventsReply(current, true, store.latest(PAGE_SIZE));
        } catch (StoreException e) {
            // The database is down, which the feed's thread warns about. Answer from memory.
            log.debug("Cannot read the changes after {}, answering from memory: {}", revision,
                    StoreException.describe(e));
            Snapshot current = snapshot;
            if (current == null) {
                throw e;
            }
            return fromMemory(current, revision);
        }
    }

    private static EventsReply fromMemory(Snapshot current, long revision) {
        return revision >= current.revision()
                ? new EventsReply(revision, false, List.of())
                : new EventsReply(current.revision(), true, current.latest());
    }

    /** The status as of now: the scanner's last known record and the server's time. */
    String statusJson() {
        Snapshot current = snapshot;
        return LiveMessages.statusBody(Instant.now(), current == null ? null : current.scannerJson());
    }

    @Override
    public synchronized void start() {
        if (thread != null) {
            return;
        }
        ChangeListener listener = changeListeners.get();
        changes = listener;
        thread = Thread.ofPlatform().name("event-feed").daemon().start(() -> follow(listener));
    }

    @Override
    public synchronized void stop() {
        if (thread == null) {
            return;
        }
        ChangeListener listener = changes;
        changes = null;
        thread.interrupt(); // ends a pause
        listener.close(); // ends a wait for notifications
        try {
            thread.join(Duration.ofSeconds(10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return thread != null;
    }

    /**
     * The feed's thread: wait, read, announce, until stopped. Nothing thrown may end it, not even
     * an {@link Error}, or this machine would serve a list that never changes again.
     */
    private void follow(ChangeListener listener) {
        boolean failed = false; // in the last round, to listen or to read
        boolean listenReported = false;
        try (listener) {
            while (changes == listener) {
                Throwable listenFailure = null;
                try {
                    // Straight after a failure, look at once: the pause has been the wait.
                    listener.await(failed ? Duration.ZERO : untilNextLook());
                } catch (Throwable e) {
                    listenFailure = e;
                }
                if (changes != listener) {
                    return;
                }
                // Before reading too: with the database down, a read takes seconds to fail.
                announceSafely();
                // A notification only hastens an update, so read even if listening failed.
                try {
                    read();
                    if (readFailing) {
                        readFailing = false;
                        log.info("Following the database again");
                    }
                    // Reported only if reading works: otherwise the whole database is down.
                    if (listenFailure != null && !listenReported) {
                        listenReported = true;
                        log.warn("Cannot listen for changes, reading every second instead: {}",
                                StoreException.describe(listenFailure), StoreException.traceOf(listenFailure));
                    }
                } catch (Throwable e) {
                    if (changes != listener) {
                        return;
                    }
                    if (!readFailing) {
                        readFailing = true;
                        log.warn("Cannot follow the database, retrying every second: {}",
                                StoreException.describe(e), StoreException.traceOf(e));
                    }
                }
                if (listenFailure == null && listenReported) {
                    listenReported = false;
                    log.info("Listening for changes again");
                }
                announceSafely();
                failed = readFailing || listenFailure != null;
                if (failed) {
                    Thread.sleep(RETRY_PAUSE);
                }
            }
        } catch (InterruptedException e) {
            // Stopped.
        }
    }

    /** The poll interval, cut short if the status is due before that. */
    private Duration untilNextLook() {
        if (snapshot == null) {
            return pollInterval;
        }
        Duration untilStatus = statusInterval.minusNanos(System.nanoTime() - statusAnnouncedAt);
        return untilStatus.compareTo(pollInterval) < 0 ? untilStatus : pollInterval;
    }

    private void read() {
        long current = store.currentRevision();
        Snapshot before = snapshot;
        if (before == null || current < before.revision()) {
            String scannerJson = store.statusJson().orElse(null);
            snapshot = new Snapshot(current, store.latest(PAGE_SIZE), scannerJson);
            if (before == null) {
                // Nothing is announced on the first load; the status is next due an interval on.
                announcedScannerJson = scannerJson;
                statusAnnouncedAt = System.nanoTime();
            } else {
                log.warn("The revision went back from {} to {}, starting again", before.revision(), current);
                tell(Listener::restarted);
            }
            return;
        }
        readChanges();
        Snapshot read = snapshot;
        snapshot = new Snapshot(read.revision(), read.latest(), store.statusJson().orElse(null));
    }

    private void readChanges() {
        List<StoredEvent> changed;
        do {
            changed = store.changedAfter(snapshot.revision(), BATCH_SIZE);
            if (changed.isEmpty()) {
                return;
            }
            // Memory first, so that whoever starts listening now does not miss these.
            snapshot = new Snapshot(changed.getLast().revision(), store.latest(PAGE_SIZE), snapshot.scannerJson());
            for (StoredEvent event : changed) {
                tell(listener -> listener.event(event));
            }
        } while (changed.size() == BATCH_SIZE);
    }

    private void announceSafely() {
        try {
            announceStatusIfDue();
        } catch (Throwable e) {
            log.error("Cannot announce the status", e);
        }
    }

    private void announceStatusIfDue() {
        Snapshot current = snapshot;
        if (current == null
                || Objects.equals(current.scannerJson(), announcedScannerJson)
                && System.nanoTime() - statusAnnouncedAt < statusInterval.toNanos()) {
            return;
        }
        announcedScannerJson = current.scannerJson();
        statusAnnouncedAt = System.nanoTime();
        String status = statusJson();
        tell(listener -> listener.status(status));
    }

    private void tell(Consumer<Listener> news) {
        for (Listener listener : listeners) {
            try {
                news.accept(listener);
            } catch (Throwable e) {
                log.error("An event feed listener failed", e);
            }
        }
    }

    private static List<StoredEvent> first(List<StoredEvent> events, int limit) {
        return events.subList(0, Math.min(limit, events.size()));
    }
}

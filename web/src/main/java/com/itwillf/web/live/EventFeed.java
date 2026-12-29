package com.itwillf.web.live;

import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.EventLog;
import com.itwillf.core.feed.PageEvent;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Follows the scanner: keeps the latest events and the scanner's status in memory and tells
 * listeners what changed. While the scanner is away, the page is served from memory. All methods are
 * safe from any thread.
 */
final class EventFeed implements SmartLifecycle {

    /** Called one at a time, on a thread of the feed, so it must not block. */
    interface Listener {
        void event(PageEvent event);

        void status(String statusJson);

        /**
         * What was sent may no longer hold, and what changed since is not known: after a long absence
         * of the scanner, or if its database was restored from a backup.
         */
        void restarted();
    }

    private static final Logger log = LoggerFactory.getLogger(EventFeed.class);

    /** How often the status is announced even if the scanner's record is unchanged. */
    private static final Duration STATUS_INTERVAL = Duration.ofSeconds(10);
    /** The scanner sends something every 10 s. */
    private static final Duration MAX_SILENCE = Duration.ofSeconds(30);
    private static final Duration RETRY_PAUSE = Duration.ofSeconds(1);

    private static final int PAGE_SIZE = 50;
    /** More changes than this and a caller is better off with the latest list. */
    private static final int CATCH_UP_LIMIT = 200;

    private final ScannerLink scanner;
    private final Duration statusInterval;
    private final Duration maxSilence;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final EventLog events = new EventLog();

    private volatile String scannerJson;
    /** Null while the scanner is away. */
    private volatile ScannerLink.Stream stream;
    private volatile long heardAt;

    /** Held while listeners are told something. */
    private final Object telling = new Object();
    private String announcedScannerJson;
    private long statusAnnouncedAt;

    // Guarded by this. The threads read running without it.
    private Thread follower;
    private Thread clock;
    private volatile boolean running;

    EventFeed(ScannerLink scanner) {
        this(scanner, STATUS_INTERVAL, MAX_SILENCE);
    }

    EventFeed(ScannerLink scanner, Duration statusInterval, Duration maxSilence) {
        this.scanner = scanner;
        this.statusInterval = statusInterval;
        this.maxSilence = maxSilence;
    }

    void addListener(Listener listener) {
        listeners.add(listener);
    }

    /** False until the scanner has been heard once. */
    boolean loaded() {
        return events.isLoaded();
    }

    long revision() {
        return events.revision();
    }

    /** The newest events, at most 50. */
    Changes latest(int limit) {
        synchronized (events) {
            return new Changes(events.revision(), false, events.latest(Math.min(limit, PAGE_SIZE)));
        }
    }

    /**
     * What changed after {@code revision}. A reset, carrying the latest list, if that is more than
     * 200 events, or not known, or if the caller is ahead of the scanner.
     */
    Changes since(long revision) {
        synchronized (events) {
            if (revision > events.revision() && stream == null) {
                // From a machine that heard the scanner for a little longer than this one.
                return new Changes(revision, false, List.of());
            }
            Changes changes = events.since(revision, CATCH_UP_LIMIT);
            return changes != null ? changes : new Changes(events.revision(), true, events.latest(PAGE_SIZE));
        }
    }

    /** The status as of now: the scanner's last known record and the server's time. */
    String statusJson() {
        return LiveMessages.statusBody(Instant.now(), scannerJson);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        follower = Thread.ofPlatform().name("event-feed").daemon().start(this::follow);
        clock = Thread.ofPlatform().name("event-feed-clock").daemon().start(this::watch);
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        hangUp();
        follower.interrupt();
        clock.interrupt();
        try {
            follower.join(Duration.ofSeconds(5));
            clock.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    /**
     * Connect, take in line after line, and again, until stopped. Nothing thrown may end this, not
     * even an {@link Error}, or this machine would serve a list that never changes again.
     */
    private void follow() {
        boolean reported = false;
        while (running) {
            try (var open = scanner.open(events.isLoaded() ? events.revision() : -1)) {
                heardAt = System.nanoTime();
                stream = open;
                for (ScannerLink.Line line; running && (line = open.next()) != null; ) {
                    heardAt = System.nanoTime();
                    take(line);
                    if (reported) {
                        reported = false;
                        log.info("Following the scanner again");
                    }
                }
                throw new IOException("The scanner ended its feed");
            } catch (Throwable e) {
                if (running && !reported) {
                    reported = true;
                    log.warn("Cannot follow the scanner, retrying every second: {}", e.toString());
                }
            } finally {
                stream = null;
            }
            try {
                Thread.sleep(running ? RETRY_PAUSE : Duration.ZERO);
            } catch (InterruptedException e) {
                // Stopped, or a leftover of a wait that was cut off. The loop knows.
            }
        }
    }

    private void take(ScannerLink.Line line) {
        Changes changes = line.changes();
        boolean first = !events.isLoaded();
        // Memory first, so that whoever starts listening now does not miss these.
        if (changes.reset()) {
            events.load(changes.revision(), line.completeAfter(), changes.events());
        } else {
            events.add(changes.revision(), changes.events());
        }
        if (line.scannerJson() != null) {
            scannerJson = line.scannerJson();
        }
        synchronized (telling) {
            if (first) {
                // Nothing is announced on the first load; the status is next due an interval on.
                announcedScannerJson = scannerJson;
                statusAnnouncedAt = System.nanoTime();
                return;
            }
            if (changes.reset()) {
                log.warn("Starting again at revision {}", changes.revision());
                tell(Listener::restarted);
            } else {
                changes.events().forEach(event -> tell(listener -> listener.event(event)));
            }
        }
        announceStatusIfDue();
    }

    /** Announces the status in time, also while the scanner is away, and notices if it has gone silent. */
    private void watch() {
        long pauseMs = Math.clamp(Math.min(statusInterval.toMillis(), maxSilence.toMillis()) / 10, 10, 1_000);
        while (running) {
            try {
                Thread.sleep(pauseMs);
                announceStatusIfDue();
                if (stream != null && System.nanoTime() - heardAt > maxSilence.toNanos()) {
                    log.warn("The scanner has been silent for {} s, connecting again", maxSilence.toSeconds());
                    hangUp();
                }
            } catch (InterruptedException e) {
                // Stopped.
            } catch (Throwable e) {
                log.error("Cannot announce the status", e);
            }
        }
    }

    private void hangUp() {
        ScannerLink.Stream open = stream;
        if (open != null) {
            open.close();
        }
    }

    private void announceStatusIfDue() {
        synchronized (telling) {
            String current = scannerJson;
            if (!events.isLoaded()
                    || Objects.equals(current, announcedScannerJson)
                    && System.nanoTime() - statusAnnouncedAt < statusInterval.toNanos()) {
                return;
            }
            announcedScannerJson = current;
            statusAnnouncedAt = System.nanoTime();
            String status = statusJson();
            tell(listener -> listener.status(status));
        }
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
}

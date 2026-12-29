package com.itwillf.web.testing;

import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.EventLog;
import com.itwillf.core.feed.FeedLine;
import com.itwillf.core.feed.PageEvent;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.EventJson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Stands in for the scanner: sends the web app what a test publishes, in the lines the scanner uses.
 * Everything is in memory.
 */
public final class FakeScanner implements AutoCloseable {

    /** What each connection asked for, such as "since=3", or null. */
    public final List<String> asked = new CopyOnWriteArrayList<>();
    /** The scanner sends a line at least this often. */
    public volatile long patienceMs = 1_000;

    private final EventLog events = new EventLog();
    private String status;
    private long version;
    private HttpServer server;
    private int port;

    public FakeScanner() {
        events.load(0, 0, List.of());
        start();
    }

    public String url() {
        return "http://localhost:" + port;
    }

    /** Answers again after {@link #stop}, on the same port, with everything it had. */
    public synchronized void start() {
        try {
            server = HttpServer.create(new InetSocketAddress(port), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        port = server.getAddress().getPort();
        HttpServer current = server;
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/feed", exchange -> send(exchange, current));
        server.start();
    }

    /** Ends every connection and refuses new ones. */
    public synchronized void stop() {
        if (server != null) {
            HttpServer stopped = server;
            server = null;
            notifyAll();
            stopped.stop(0);
        }
    }

    @Override
    public void close() {
        stop();
    }

    public synchronized void publish(List<Event> published) {
        long revision = events.revision();
        var changed = new ArrayList<PageEvent>();
        for (Event event : published) {
            Event numbered = event.withRevision(++revision);
            changed.add(new PageEvent(numbered.id(), revision, numbered.startedAt(),
                    numbered.endReason() != EndReason.MERGED, EventJson.write(numbered)));
        }
        events.add(revision, changed);
        changed();
    }

    public void publish(Event event) {
        publish(List.of(event));
    }

    public synchronized void heartbeat(ScannerStatus scanner) {
        status = EventJson.write(scanner);
        changed();
    }

    /** As if its database had been restored from a backup of that time. */
    public synchronized void goBackTo(long revision) {
        List<PageEvent> kept = events.all().events().stream().filter(event -> event.revision() <= revision).toList();
        events.load(revision, 0, kept);
        changed();
    }

    /** Forgets what changed, as a scanner that was down for long: who comes back gets everything. */
    public synchronized void forgetChanges() {
        events.load(events.revision(), events.revision(), events.all().events());
    }

    private void changed() {
        version++;
        notifyAll();
    }

    private void send(HttpExchange exchange, HttpServer from) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        asked.add(query);
        long revision = query == null ? -1 : Long.parseLong(query.substring("since=".length()));
        long seen = -1;
        try (exchange) {
            exchange.sendResponseHeaders(200, 0);
            while (true) {
                String line;
                synchronized (this) {
                    if (server == from && version == seen) {
                        wait(patienceMs);
                    }
                    if (server != from) {
                        return;
                    }
                    Changes changes = events.since(revision, Integer.MAX_VALUE);
                    changes = changes == null ? events.all() : changes;
                    line = FeedLine.write(changes, events.completeAfter(), status);
                    revision = changes.revision();
                    seen = version;
                }
                exchange.getResponseBody().write(line.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

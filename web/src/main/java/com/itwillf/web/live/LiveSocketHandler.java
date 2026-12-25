package com.itwillf.web.live;

import com.itwillf.store.StoredEvent;
import jakarta.websocket.Session;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * {@code /ws}: greets each open page with the revision and status, then passes on what the feed
 * announces. What a page sends is ignored.
 */
class LiveSocketHandler extends TextWebSocketHandler implements EventFeed.Listener, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LiveSocketHandler.class);

    private static final int QUEUE_CAPACITY = 256;
    private static final int INCOMING_LIMIT = 1024;
    private static final Duration PING_INTERVAL = Duration.ofSeconds(25);
    /** How long a shutdown waits for the close frames to go out. */
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(2);
    /** The longest one write may block. */
    private static final Duration WRITE_LIMIT = Duration.ofSeconds(10);

    /** A client that answers no ping for this long is gone. Not final, for tests. */
    volatile Duration silenceLimit = Duration.ofSeconds(60);

    private final EventFeed feed;
    private final Map<String, ClientConnection> connections = new ConcurrentHashMap<>();
    private final ScheduledExecutorService pinger = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("socket-pinger").daemon().factory());
    private volatile boolean shuttingDown;

    LiveSocketHandler(EventFeed feed) {
        this.feed = feed;
        pinger.scheduleAtFixedRate(() -> broadcast(PingMessage::new),
                PING_INTERVAL.toMillis(), PING_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(INCOMING_LIMIT);
        session.setBinaryMessageSizeLimit(INCOMING_LIMIT);
        limitWaits(session);
        ClientConnection connection = new ClientConnection(session, QUEUE_CAPACITY);
        // Registered before the revision is read, so that nothing falls between the two.
        connections.put(session.getId(), connection);
        if (shuttingDown) {
            drop(session, CloseStatus.GOING_AWAY);
        } else if (!feed.loaded()) {
            drop(session, CloseStatus.SERVICE_OVERLOAD); // try again later
        } else {
            connection.send(new TextMessage(LiveMessages.hello(feed.revision(), feed.statusJson())));
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("Lost client {}", session.getId(), exception);
        drop(session, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        drop(session, status);
    }

    @Override
    public void event(StoredEvent event) {
        TextMessage message = new TextMessage(LiveMessages.event(event));
        broadcast(() -> message);
    }

    @Override
    public void status(String statusJson) {
        TextMessage message = new TextMessage(LiveMessages.status(statusJson));
        broadcast(() -> message);
    }

    @Override
    public void restarted() {
        closeAll(CloseStatus.SERVICE_RESTARTED);
    }

    /** Published before the web server stops, so the close frames can still be sent. */
    @EventListener(ContextClosedEvent.class)
    void shutDown() {
        shuttingDown = true;
        pinger.shutdownNow();
        long deadline = System.nanoTime() + SHUTDOWN_WAIT.toNanos();
        for (ClientConnection connection : closeAll(CloseStatus.GOING_AWAY)) {
            connection.awaitClosed(Duration.ofNanos(deadline - System.nanoTime()));
        }
    }

    /** For a context that fails to start and so never publishes that it closed. */
    @Override
    public void close() {
        pinger.shutdownNow();
    }

    int connectionCount() {
        return connections.size();
    }

    Collection<ClientConnection> connections() {
        return connections.values();
    }

    private void broadcast(Supplier<WebSocketMessage<?>> message) {
        connections.forEach((id, connection) -> {
            if (!connection.send(message.get())) {
                connections.remove(id, connection);
            }
        });
    }

    private void drop(WebSocketSession session, CloseStatus status) {
        ClientConnection connection = connections.remove(session.getId());
        if (connection != null) {
            connection.close(status);
        }
    }

    private List<ClientConnection> closeAll(CloseStatus status) {
        List<ClientConnection> all = List.copyOf(connections.values());
        connections.values().removeAll(all);
        all.forEach(connection -> connection.close(status));
        return all;
    }

    /** Tomcat's own settings, so that no write and no silent client lasts forever. */
    private void limitWaits(WebSocketSession session) {
        Session tomcat = ((NativeWebSocketSession) session).getNativeSession(Session.class);
        tomcat.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", WRITE_LIMIT.toMillis());
        tomcat.getUserProperties().put("org.apache.tomcat.websocket.READ_IDLE_TIMEOUT_MS", silenceLimit.toMillis());
    }
}

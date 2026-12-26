package com.itwillf.web.live;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * One open page: a bounded queue of messages and a virtual thread that writes them. No method but
 * {@link #awaitClosed} blocks. A client that cannot keep up or cannot be written to is closed.
 */
final class ClientConnection {

    private static final Logger log = LoggerFactory.getLogger(ClientConnection.class);

    /** How long a write under way may take to finish before closing cuts it off. */
    private static final Duration CLOSE_GRACE = Duration.ofSeconds(1);

    private final WebSocketSession session;
    private final BlockingQueue<WebSocketMessage<?>> queue;
    private final Thread writer;
    private final AtomicBoolean closing = new AtomicBoolean();
    private final CountDownLatch closed = new CountDownLatch(1);

    ClientConnection(WebSocketSession session, int capacity) {
        this.session = session;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.writer = Thread.ofVirtual().name("socket-writer-" + session.getId()).start(this::write);
    }

    /** Queues the message. False if this connection is closed, or now closes for being full. */
    boolean send(WebSocketMessage<?> message) {
        if (closing.get()) {
            return false;
        }
        if (queue.offer(message)) {
            return true;
        }
        log.debug("Closing client {}, which cannot keep up", session.getId());
        close(CloseStatus.SERVICE_OVERLOAD);
        return false;
    }

    /** Drops what is queued and closes the session, on another thread. Only the first call counts. */
    void close(CloseStatus status) {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        queue.clear();
        queue.offer(new PingMessage()); // wakes an idle writer, which sends nothing more
        Thread.ofVirtual().name("socket-closer-" + session.getId()).start(() -> end(status));
    }

    /** True once the session has been closed and the writer has ended. */
    boolean awaitClosed(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            return closed.await(timeout.toNanos(), TimeUnit.NANOSECONDS)
                    && writer.join(Duration.ofNanos(deadline - System.nanoTime()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void write() {
        try {
            while (true) {
                WebSocketMessage<?> message = queue.take();
                if (closing.get()) {
                    return;
                }
                session.sendMessage(message);
            }
        } catch (InterruptedException e) {
            // Cut off by end().
        } catch (Exception e) {
            log.debug("Cannot send to client {}", session.getId(), e);
        } finally {
            close(CloseStatus.SERVER_ERROR); // does nothing if already closing
        }
    }

    private void end(CloseStatus status) {
        try {
            // Interrupting a write breaks the socket, so only a write that is stuck gets it.
            if (!writer.join(CLOSE_GRACE)) {
                writer.interrupt();
            }
            session.close(status);
        } catch (Exception e) {
            log.debug("Cannot close client {}", session.getId(), e);
        } finally {
            closed.countDown();
        }
    }
}

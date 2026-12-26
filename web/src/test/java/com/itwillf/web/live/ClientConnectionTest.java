package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

class ClientConnectionTest {

    private static final Duration SOON = Duration.ofSeconds(5);

    @Test
    void sendsInOrder() {
        var client = new FakeSession();
        client.unblock();
        var connection = new ClientConnection(client.session, 4);

        assertThat(connection.send(new TextMessage("1"))).isTrue();
        assertThat(connection.send(new TextMessage("2"))).isTrue();

        client.awaitSent(2);
        assertThat(client.sent).containsExactly("1", "2");
        connection.close(CloseStatus.NORMAL);
        assertThat(connection.awaitClosed(SOON)).isTrue();
        assertThat(client.closes).containsExactly(CloseStatus.NORMAL);
    }

    @Test
    void aSlowClientIsClosedAndDoesNotHoldUpOthers() {
        var slow = new FakeSession();
        var quick = new FakeSession();
        quick.unblock();
        var toSlow = new ClientConnection(slow.session, 4);
        var toQuick = new ClientConnection(quick.session, 4);
        long started = System.nanoTime();

        toSlow.send(new TextMessage("0"));
        slow.awaitSending();
        for (int i = 1; i <= 4; i++) {
            assertThat(toSlow.send(new TextMessage("" + i))).isTrue();
        }
        assertThat(toSlow.send(new TextMessage("5"))).isFalse(); // message capacity+2
        assertThat(toSlow.send(new TextMessage("6"))).isFalse();
        assertThat(toQuick.send(new TextMessage("a"))).isTrue();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(500));
        quick.awaitSent(1);
        assertThat(toSlow.awaitClosed(SOON)).isTrue(); // the stuck writer has ended too
        assertThat(slow.closes).containsExactly(CloseStatus.SERVICE_OVERLOAD);
        toQuick.close(CloseStatus.NORMAL);
    }

    @Test
    void closingReturnsAtOnceAndEndsAWriterThatOnlyClosingTheSessionFrees() {
        var client = new FakeSession();
        client.ignoresInterrupts = true;
        var connection = new ClientConnection(client.session, 4);
        connection.send(new TextMessage("0"));
        client.awaitSending();
        long started = System.nanoTime();

        connection.close(CloseStatus.SERVICE_RESTARTED);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(500));
        assertThat(connection.awaitClosed(SOON)).isTrue();
        assertThat(client.closes).containsExactly(CloseStatus.SERVICE_RESTARTED);
    }

    @Test
    void aFailedSendClosesTheConnection() {
        var client = new FakeSession();
        client.failure = new IOException("gone");
        client.unblock();
        var connection = new ClientConnection(client.session, 4);

        connection.send(new TextMessage("0"));

        assertThat(connection.awaitClosed(SOON)).isTrue();
        assertThat(connection.send(new TextMessage("1"))).isFalse();
        assertThat(client.closes).containsExactly(CloseStatus.SERVER_ERROR);
    }

    /** A session whose sendMessage blocks until unblocked or closed. */
    private static final class FakeSession {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final List<CloseStatus> closes = new CopyOnWriteArrayList<>();
        private final CountDownLatch sending = new CountDownLatch(1);
        private final CountDownLatch unblocked = new CountDownLatch(1);
        volatile boolean ignoresInterrupts;
        volatile IOException failure;

        final WebSocketSession session = (WebSocketSession) Proxy.newProxyInstance(
                WebSocketSession.class.getClassLoader(), new Class<?>[] {WebSocketSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "sendMessage" -> {
                        send((TextMessage) args[0]);
                        yield null;
                    }
                    case "close" -> {
                        closes.add((CloseStatus) args[0]);
                        unblock();
                        yield null;
                    }
                    case "getId" -> "fake";
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        private void send(TextMessage message) throws IOException, InterruptedException {
            sending.countDown();
            while (true) {
                try {
                    unblocked.await();
                    break;
                } catch (InterruptedException e) {
                    if (!ignoresInterrupts) {
                        throw e;
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
            sent.add(message.getPayload());
        }

        void unblock() {
            unblocked.countDown();
        }

        void awaitSending() {
            awaitLatch(sending);
        }

        void awaitSent(int count) {
            org.awaitility.Awaitility.await().atMost(SOON).until(() -> sent.size() >= count);
        }

        private static void awaitLatch(CountDownLatch latch) {
            try {
                assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}

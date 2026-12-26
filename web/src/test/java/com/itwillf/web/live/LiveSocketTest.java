package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.itwillf.store.Publisher;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.itwillf.web.WebApplication;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class LiveSocketTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<AutoCloseable> open = new ArrayList<>();
    private String url;
    private HikariDataSource pool;
    private Publisher publisher;
    private ConfigurableApplicationContext app;
    private int coins;

    @BeforeEach
    void createDatabase() {
        url = TestDatabase.freshUrl();
        pool = Database.open(url, 1);
        publisher = new EventStore(pool).claim();
    }

    @AfterEach
    void stop() throws Exception {
        for (AutoCloseable client : open) {
            client.close();
        }
        if (app != null) {
            app.close();
        }
        pool.close();
    }

    @Test
    void firstMessageIsHelloWithRevisionAndStatus() {
        publish(2);
        publisher.heartbeat(new ScannerStatus(T0, 2914, List.of(new ExchangeStatus("binance", true))));
        start();

        JsonNode hello = connect().next();

        assertThat(hello.get("type").asString()).isEqualTo("hello");
        assertThat(hello.get("revision").asLong()).isEqualTo(2);
        assertThat(hello.get("status").get("scanner").get("pairCount").asInt()).isEqualTo(2914);
        assertThat(Instant.parse(hello.get("status").get("serverTime").asString()))
                .isBetween(Instant.now().minusSeconds(5), Instant.now());
    }

    @Test
    void aPublishedEventArrivesWithinTwoSeconds() {
        start();
        Client client = connect();
        client.next();

        publish(1);

        JsonNode message = client.next("event", Duration.ofSeconds(2));
        assertThat(message.get("event").get("coin").asString()).isEqualTo("C0");
        assertThat(message.get("event").get("revision").asLong()).isEqualTo(1);
    }

    @Test
    void aChangedStatusIsSent() {
        start();
        Client client = connect();
        client.next();

        publisher.heartbeat(new ScannerStatus(T0, 7, List.of()));

        JsonNode message = client.next("status", Duration.ofSeconds(8));
        assertThat(message.get("status").get("scanner").get("pairCount").asInt()).isEqualTo(7);
    }

    @Test
    void everyClientGetsEveryEventInOrder() {
        start();
        List<Client> clients = IntStream.range(0, 20).mapToObj(i -> connect()).toList();
        clients.forEach(Client::next);

        for (int i = 0; i < 10; i++) {
            publish(10);
        }

        List<Long> all = LongStream.rangeClosed(1, 100).boxed().toList();
        for (Client client : clients) {
            List<Long> revisions = IntStream.range(0, 100)
                    .mapToObj(i -> client.next("event", Duration.ofSeconds(5)).get("event").get("revision").asLong())
                    .toList();
            assertThat(revisions).isEqualTo(all);
        }
    }

    @Test
    void refusesAnotherOrigin() {
        start();

        assertThatThrownBy(() -> connect("https://evil.example")).hasStackTraceContaining("403");

        assertThat(connect("https://itwillf.com").next().get("type").asString()).isEqualTo("hello");
    }

    @Test
    void ignoresWhatTheClientSends() throws Exception {
        start();
        Client client = connect();
        client.next();

        client.session.sendMessage(new TextMessage("x".repeat(1024)));
        client.session.sendMessage(new TextMessage("{\"type\":\"hello\"}"));
        publish(1);
        assertThat(client.next("event", Duration.ofSeconds(2))).isNotNull();
        assertThat(handler().connectionCount()).isEqualTo(1);

        client.session.sendMessage(new TextMessage("x".repeat(1025)));
        assertThat(client.closeStatus().getCode()).isEqualTo(CloseStatus.TOO_BIG_TO_PROCESS.getCode());
        awaitNoConnections();
    }

    @Test
    void closesClientsWhenTheFeedRestarts() throws IOException {
        publish(2);
        start();
        Socket client = rawClient();
        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 1);

        sql("begin", "delete from event where revision > 1", "update publisher set revision = 1", "commit");

        assertThat(closeCode(client)).isEqualTo(1012);
        awaitNoConnections();
        assertThat(connect().next().get("revision").asLong()).isEqualTo(1);
    }

    @Test
    void closesClientsOnShutdown() {
        start();
        List<Client> clients = IntStream.range(0, 5).mapToObj(i -> connect()).toList();
        clients.forEach(Client::next);

        app.close();

        for (Client client : clients) {
            assertThat(client.closeStatus().getCode()).isEqualTo(1001);
        }
    }

    /** Tomcat closes sockets as it stops too; this shows they are closed before that. */
    @Test
    void closesClientsAsSoonAsTheContextCloses() {
        start();
        Client client = connect();
        client.next();

        app.publishEvent(new ContextClosedEvent(app));

        assertThat(client.closeStatus().getCode()).isEqualTo(1001);
        assertThat(handler().connectionCount()).isZero();
        assertThat(connect().closeStatus().getCode()).isEqualTo(1001); // and no newcomers
    }

    @Test
    void asksClientsToTryLaterBeforeTheFirstLoad() throws IOException {
        TestDatabase.cutOff(url);
        try {
            start(false);

            assertThat(closeCode(rawClient())).isEqualTo(1013);
            awaitNoConnections();
        } finally {
            TestDatabase.restore(url);
        }
    }

    @Test
    void forgetsAClientThatVanishes() throws IOException {
        start();
        Socket socket = rawClient();
        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 1);
        ClientConnection connection = handler().connections().iterator().next();

        socket.setSoLinger(true, 0); // reset, as a lost network would end it
        socket.close();

        awaitNoConnections();
        assertThat(connection.awaitClosed(Duration.ofSeconds(5))).isTrue();
    }

    @Test
    void dropsAClientThatStopsReadingAndGoesOnServingTheOthers() throws IOException {
        start();
        Client healthy = connect();
        healthy.next();
        healthy.session.setTextMessageSizeLimit(1 << 20);
        rawClient();
        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 2);
        List<ClientConnection> both = List.copyOf(handler().connections());

        // Far more than the socket's buffers and the queue hold.
        String padding = "X".repeat(2000);
        long received = 0;
        for (int batch = 0; batch < 40 && handler().connectionCount() == 2; batch++) {
            publisher.publish(IntStream.range(0, 50).mapToObj(i -> EventSamples.pump(
                    UUID.randomUUID(), padding + coins++, Level.MOVE, Phase.BUILDING, T0, T0)).toList());
            for (int i = 0; i < 50; i++) {
                assertThat(healthy.next("event", Duration.ofSeconds(5)).get("event").get("revision").asLong())
                        .isEqualTo(++received);
            }
        }

        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 1);
        ClientConnection dropped = both.stream()
                .filter(connection -> !handler().connections().contains(connection))
                .findFirst().orElseThrow();
        assertThat(dropped.awaitClosed(Duration.ofSeconds(20))).isTrue();
    }

    @Test
    void pingsAndDropsAClientThatStaysSilent() throws IOException {
        start();
        handler().silenceLimit = Duration.ofSeconds(1);
        Socket socket = rawClient();
        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 1);

        // Never answers, so the server gives it up.
        await().atMost(Duration.ofSeconds(25)).until(() -> handler().connectionCount() == 0);
        socket.close();
    }

    @Test
    void pingsEvery25Seconds() throws IOException {
        start();
        Socket socket = rawClient();
        socket.setSoTimeout(28_000);
        long connected = System.nanoTime();

        nextFrame(socket, 0x9);

        assertThat(Duration.ofNanos(System.nanoTime() - connected))
                .isBetween(Duration.ofSeconds(1), Duration.ofSeconds(27));
    }

    private void start() {
        start(true);
    }

    private void start(boolean awaitLoad) {
        app = SpringApplication.run(WebApplication.class,
                "--server.port=0", "--itwillf.live=true", "--itwillf.database-url=" + url);
        if (awaitLoad) {
            await().atMost(Duration.ofSeconds(10)).until(app.getBean(EventFeed.class)::loaded);
        }
    }

    private LiveSocketHandler handler() {
        return app.getBean(LiveSocketHandler.class);
    }

    private void awaitNoConnections() {
        await().atMost(Duration.ofSeconds(5)).until(() -> handler().connectionCount() == 0);
    }

    private int port() {
        return Integer.parseInt(app.getEnvironment().getProperty("local.server.port"));
    }

    private Client connect() {
        return connect(null);
    }

    private Client connect(String origin) {
        var client = new Client();
        var headers = new WebSocketHttpHeaders();
        if (origin != null) {
            headers.setOrigin(origin);
        }
        try {
            client.session = new StandardWebSocketClient()
                    .execute(client, headers, URI.create("ws://localhost:" + port() + "/ws"))
                    .get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        open.add(client.session);
        return client;
    }

    /** A bare socket that has done the handshake and reads nothing further unless told to. */
    private Socket rawClient() throws IOException {
        var socket = new Socket();
        open.add(socket);
        socket.setReceiveBufferSize(4096);
        socket.connect(new InetSocketAddress("localhost", port()));
        socket.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        var response = new StringBuilder();
        while (!response.toString().endsWith("\r\n\r\n")) {
            response.append((char) socket.getInputStream().read());
        }
        assertThat(response).startsWith("HTTP/1.1 101");
        return socket;
    }

    /** The code of the close frame. Tomcat's own client reports 1012 and 1013 as 1002. */
    private static int closeCode(Socket socket) throws IOException {
        socket.setSoTimeout(8_000);
        byte[] payload = nextFrame(socket, 0x8);
        return (payload[0] & 0xff) << 8 | payload[1] & 0xff;
    }

    /** The payload of the next frame with this opcode, passing over others. */
    private static byte[] nextFrame(Socket socket, int wanted) throws IOException {
        InputStream in = socket.getInputStream();
        while (true) {
            int first = in.read();
            assertThat(first).as("a frame with opcode %d before the end", wanted).isNotNegative();
            int length = in.read();
            if (length == 126) {
                length = in.read() << 8 | in.read();
            }
            byte[] payload = in.readNBytes(length);
            if ((first & 0x0f) == wanted) {
                return payload;
            }
        }
    }

    private void publish(int count) {
        publisher.publish(IntStream.range(0, count).mapToObj(i -> EventSamples.pump(
                UUID.randomUUID(), "C" + coins++, Level.MOVE, Phase.BUILDING, T0, T0)).toList());
    }

    private void sql(String... statements) {
        try (var connection = Database.connect(url);
             var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Client extends TextWebSocketHandler {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession session;

        @Override
        protected void handleTextMessage(WebSocketSession from, TextMessage message) {
            messages.add(message.getPayload());
        }

        @Override
        public void afterConnectionClosed(WebSocketSession from, CloseStatus status) {
            closed.complete(status);
        }

        JsonNode next() {
            return next(Duration.ofSeconds(5));
        }

        JsonNode next(Duration within) {
            try {
                String message = messages.poll(within.toMillis(), TimeUnit.MILLISECONDS);
                assertThat(message).as("a message within %s", within).isNotNull();
                return JSON.readTree(message);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        /** The next message of this type, passing over others. */
        JsonNode next(String type, Duration within) {
            JsonNode message;
            do {
                message = next(within);
            } while (!message.get("type").asString().equals(type));
            return message;
        }

        CloseStatus closeStatus() {
            try {
                return closed.get(8, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}

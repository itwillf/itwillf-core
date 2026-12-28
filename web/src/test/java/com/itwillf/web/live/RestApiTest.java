package com.itwillf.web.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.itwillf.core.event.Level;
import com.itwillf.core.event.Phase;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.itwillf.store.testing.EventSamples;
import com.itwillf.store.testing.TestDatabase;
import com.itwillf.web.WebApplication;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RestApiTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();
    private String url;
    private ConfigurableApplicationContext app;

    @BeforeEach
    void createDatabase() {
        url = TestDatabase.freshUrl();
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
        }
        http.close();
    }

    @Test
    void returnsTheLatestEvents() {
        try (var pool = Database.open(url, 1)) {
            var publisher = new EventStore(pool).claim();
            publisher.publish(List.of(EventSamples.pump(
                    UUID.randomUUID(), "ÅBC", Level.MOVE, Phase.BUILDING, T0, T0)));
            publisher.publish(List.of(EventSamples.pump(
                    UUID.randomUUID(), "XYZ", Level.ALERT, Phase.BUILDING, T0.plusSeconds(1), T0.plusSeconds(1))));
        }
        start();

        var response = getOk("/api/events");

        assertThat(response.headers().firstValue("Cache-Control")).contains("public, max-age=1");
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("revision").asLong()).isEqualTo(2);
        assertThat(body.get("reset").asBoolean()).isFalse();
        assertThat(body.get("events").get(0).get("coin").asString()).isEqualTo("XYZ");
        assertThat(body.get("events").get(1).get("coin").asString()).isEqualTo("ÅBC");
        assertThat(body.get("events").get(1).get("headline").asString()).isEqualTo("🔺 Unusual buying on ÅBC");

        assertThat(JSON.readTree(getOk("/api/events?limit=1").body()).get("events")).hasSize(1);
        var changes = getOk("/api/events?sinceRevision=1&limit=50");
        assertThat(changes.headers().firstValue("Cache-Control")).contains("public, max-age=1");
        assertThat(JSON.readTree(changes.body()).get("events")).hasSize(1);
    }

    @Test
    void theListArrivesCompressed() throws IOException {
        try (var pool = Database.open(url, 1)) {
            new EventStore(pool).claim().publish(java.util.stream.IntStream.range(0, 50)
                    .mapToObj(i -> EventSamples.pump(
                            UUID.randomUUID(), "币" + i, Level.MOVE, Phase.BUILDING, T0, T0))
                    .toList());
        }
        start();
        String plain = getOk("/api/events").body();

        var response = send("/api/events", HttpResponse.BodyHandlers.ofByteArray(), "Accept-Encoding", "gzip");

        assertThat(response.headers().firstValue("Content-Encoding")).contains("gzip");
        try (var unzipped = new GZIPInputStream(new ByteArrayInputStream(response.body()))) {
            assertThat(new String(unzipped.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(plain);
        }
    }

    @Test
    void limitDefaultsTo50AndAllows1To50() {
        try (var pool = Database.open(url, 1)) {
            new EventStore(pool).claim().publish(java.util.stream.IntStream.range(0, 51)
                    .mapToObj(i -> EventSamples.pump(
                            UUID.randomUUID(), "C" + i, Level.MOVE, Phase.BUILDING, T0, T0))
                    .toList());
        }
        start();

        assertThat(JSON.readTree(getOk("/api/events").body()).get("events")).hasSize(50);
        assertThat(get("/api/events?limit=50").statusCode()).isEqualTo(200);
        assertThat(get("/api/events?limit=1").statusCode()).isEqualTo(200);
        assertThat(get("/api/events?limit=0").statusCode()).isEqualTo(400);
        assertThat(get("/api/events?limit=51").statusCode()).isEqualTo(400);
        assertThat(get("/api/events?limit=abc").statusCode()).isEqualTo(400);
        assertThat(get("/api/events?limit=51&sinceRevision=0").statusCode()).isEqualTo(400);
        // With both, sinceRevision wins.
        assertThat(JSON.readTree(getOk("/api/events?limit=1&sinceRevision=0").body()).get("events")).hasSize(51);
    }

    @Test
    void rejectsANegativeRevision() {
        start();
        getOk("/api/events");

        assertThat(get("/api/events?sinceRevision=-1").statusCode()).isEqualTo(400);
        assertThat(get("/api/events?sinceRevision=abc").statusCode()).isEqualTo(400);
    }

    @Test
    void answers503UntilTheFirstLoad() {
        TestDatabase.cutOff(url);
        try {
            start();

            assertThat(get("/api/events").statusCode()).isEqualTo(503);
            assertThat(get("/api/events?sinceRevision=0").statusCode()).isEqualTo(503);
            assertThat(get("/api/status").statusCode()).isEqualTo(503);
        } finally {
            TestDatabase.restore(url);
        }

        getOk("/api/events");
        getOk("/api/status");
    }

    @Test
    void statusShowsTheScannerRecord() {
        try (var pool = Database.open(url, 1)) {
            new EventStore(pool).claim().heartbeat(
                    new ScannerStatus(T0, 2914, List.of(new ExchangeStatus("binance", false))));
        }
        start();

        var response = getOk("/api/status");

        assertThat(response.headers().firstValue("Cache-Control")).contains("public, max-age=1");
        JsonNode body = JSON.readTree(response.body());
        assertThat(Instant.parse(body.get("serverTime").asString()))
                .isBetween(Instant.now().minusSeconds(5), Instant.now());
        assertThat(body.get("scanner").get("pairCount").asInt()).isEqualTo(2914);
        assertThat(body.get("scanner").get("heartbeatAt").asString()).isEqualTo(T0.toString());
        assertThat(body.get("scanner").get("exchanges").get(0).get("up").asBoolean()).isFalse();
    }

    @Test
    void healthIsUpWithTheDatabaseDown() {
        TestDatabase.cutOff(url);
        try {
            start();

            var response = get("/actuator/health");

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains("\"status\":\"UP\"");
        } finally {
            TestDatabase.restore(url);
        }
    }

    @Test
    void limitsTheRequestRateOfApiAndSocketOnly() {
        start();

        // How many pass before the first 429 depends on how long they take: 10 a second come back.
        assertThat(passedBeforeA429("/api/status")).isBetween(40, 199);
        assertThat(passedBeforeA429("/ws")).isLessThan(199);
        for (int i = 0; i < 50; i++) {
            assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
            assertThat(get("/").statusCode()).isEqualTo(200);
        }
    }

    private int passedBeforeA429(String path) {
        int passed = 0;
        while (passed < 200 && get(path).statusCode() != 429) {
            passed++;
        }
        return passed;
    }

    private void start() {
        app = SpringApplication.run(WebApplication.class,
                "--server.port=0", "--itwillf.database-url=" + url);
    }

    private HttpResponse<String> getOk(String path) {
        return await().atMost(Duration.ofSeconds(10)).until(() -> get(path), r -> r.statusCode() == 200);
    }

    private HttpResponse<String> get(String path) {
        return send(path, HttpResponse.BodyHandlers.ofString());
    }

    private <T> HttpResponse<T> send(String path, HttpResponse.BodyHandler<T> body, String... headers) {
        String port = app.getEnvironment().getProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try {
            return http.send(request.build(), body);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}

package com.itwillf.scanner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.adapters.testing.FakeBinance;
import com.itwillf.store.testing.TestDatabase;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

@ExtendWith(OutputCaptureExtension.class)
class ScannerApplicationTest {

    @Test
    void startsHealthyWithoutADatabase(CapturedOutput output) throws Exception {
        try (var app = start("")) {
            assertHealthy(app);
            assertFalse(app.containsBean("adapters"));
            assertTrue(app.getBeansOfType(DataSource.class).isEmpty());
            assertFalse(app.containsBean("marketLoop"));
            assertTrue(output.getAll().contains("No DATABASE_URL"));
        }
    }

    @Test
    void isHealthyWhileTheExchangesAreDown(CapturedOutput output) throws Exception {
        try (var app = start(TestDatabase.freshUrl())) {
            FakeBinance.await("failure", () -> output.getAll().contains("Could not read the Binance pair list"));
            FakeBinance.await("failure", () -> output.getAll().contains("Could not read the Bybit pair list"));
            assertHealthy(app);
        }
    }

    @Test
    void isHealthyWhileTheDatabaseIsDown() throws Exception {
        try (var app = start("postgresql://me:s3cret@localhost:1/db")) {
            assertEquals(2, app.getBeansOfType(DataSource.class).size());
            assertHealthy(app);
        }
    }

    /** Each hands what it still has to the next, and Spring closes a bean before those it depends on. */
    @Test
    void closesInTheOrderOfTheData() {
        try (var app = start("postgresql://me:s3cret@localhost:1/db")) {
            var order = List.of("adapters", "marketLoop", "warmUps", "eventPublisher", "historyWriter");
            for (int i = 1; i < order.size(); i++) {
                List<String> closedBefore = List.of(app.getBeanFactory().getDependentBeans(order.get(i)));
                assertTrue(closedBefore.contains(order.get(i - 1)), order.get(i) + ": " + closedBefore);
            }
        }
    }

    /** Nothing listens on port 1. */
    private static ConfigurableApplicationContext start(String databaseUrl) {
        return new SpringApplicationBuilder(ScannerApplication.class).run("--server.port=0",
                "--itwillf.database-url=" + databaseUrl,
                "--itwillf.binance.rest-url=http://localhost:1",
                "--itwillf.binance.stream-url=ws://localhost:1",
                "--itwillf.bybit.rest-url=http://localhost:1",
                "--itwillf.bybit.stream-url=ws://localhost:1");
    }

    private static void assertHealthy(ApplicationContext app) throws IOException, InterruptedException {
        String port = app.getEnvironment().getProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(5)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"UP\""), response.body());
        }
    }
}

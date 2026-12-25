package com.itwillf.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** As deployed today: itwillf.live unset and no database. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebApplicationTest {

    @LocalServerPort
    private int port;

    @Test
    void startsWithoutADatabaseAndServesNoLiveApi() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (String path : new String[] {"/api/events", "/api/status"}) {
                var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();

                assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode())
                        .as(path).isEqualTo(404);
            }
        }
    }
}

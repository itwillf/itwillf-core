package com.itwillf.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.itwillf.store.testing.TestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

class PageControllerTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private ConfigurableApplicationContext app;

    @BeforeAll
    static void needsTheBuiltPage() {
        assumeTrue(PageControllerTest.class.getResource("/static/live.html") != null, "built without the UI");
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.close();
        }
        http.close();
    }

    @Test
    void showsThePlaceholderByDefault() throws Exception {
        start();

        var page = get("/");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("Coming soon").doesNotContain("id=\"live\"");
        assertThat(page.headers().firstValue("Cache-Control")).contains("no-cache");
        assertThat(page.headers().firstValue("Content-Type")).contains("text/html;charset=UTF-8");
    }

    @Test
    void showsTheLivePageWhenLive() throws Exception {
        start("--itwillf.live=true", "--itwillf.database-url=" + TestDatabase.freshUrl());

        var page = get("/");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("id=\"live\"").doesNotContain("Coming soon");
        assertThat(page.headers().firstValue("Cache-Control")).contains("no-cache");
    }

    @Test
    void otherAddressesOfThePageRedirect() throws Exception {
        start();

        for (String path : new String[] {"/index.html", "/live.html"}) {
            var response = get(path);

            assertThat(response.statusCode()).as(path).isEqualTo(302);
            assertThat(response.headers().firstValue("Location")).as(path).contains("/");
        }
    }

    private void start(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "--server.port=0";
        System.arraycopy(args, 0, all, 1, args.length);
        app = SpringApplication.run(WebApplication.class, all);
    }

    private HttpResponse<String> get(String path) throws Exception {
        String port = app.getEnvironment().getProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

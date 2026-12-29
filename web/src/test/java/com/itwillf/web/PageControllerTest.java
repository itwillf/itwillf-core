package com.itwillf.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.itwillf.store.testing.TestDatabase;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

class PageControllerTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        assumeTrue(PageControllerTest.class.getResource("/static/index.html") != null, "built without the UI");
        app = SpringApplication.run(WebApplication.class,
                "--server.port=0", "--itwillf.database-url=" + TestDatabase.freshUrl());
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
        HTTP.close();
    }

    @Test
    void showsTheLivePage() throws Exception {
        var page = get("/");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(text(page)).contains("<div id=\"live\"></div>");
        assertThat(page.headers().firstValue("Content-Type")).contains("text/html;charset=UTF-8");
        assertThat(page.headers().firstValue("Cache-Control")).contains("no-cache");
        assertThat(page.headers().firstValue("ETag")).isPresent();
    }

    @Test
    void anUnchangedPageIsNotSentAgain() throws Exception {
        String etag = get("/").headers().firstValue("ETag").orElseThrow();

        var again = get("/", "If-None-Match", etag);

        assertThat(again.statusCode()).isEqualTo(304);
        assertThat(again.body()).isEmpty();
        assertThat(again.headers().firstValue("ETag")).contains(etag);
        assertThat(again.headers().firstValue("Cache-Control")).contains("no-cache");
        assertThat(get("/", "If-None-Match", "W/\"another\"").statusCode()).isEqualTo(200);
    }

    @Test
    void arrivesCompressed() throws Exception {
        String plain = text(get("/"));

        var page = get("/", "Accept-Encoding", "gzip");

        assertThat(page.headers().firstValue("Content-Encoding")).contains("gzip");
        assertThat(page.body().length).isLessThan(plain.length() / 2);
        try (var unzipped = new GZIPInputStream(new ByteArrayInputStream(page.body()))) {
            assertThat(new String(unzipped.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo(plain);
        }
    }

    /** What a browser does on every visit after the first. */
    @Test
    void anUnchangedPageIsNotSentAgainToABrowserThatTakesGzip() throws Exception {
        String etag = get("/", "Accept-Encoding", "gzip").headers().firstValue("ETag").orElseThrow();

        var again = get("/", "Accept-Encoding", "gzip", "If-None-Match", etag);

        assertThat(again.statusCode()).isEqualTo(304);
        assertThat(again.body()).isEmpty();
    }

    /** During a deploy, a page from one version may ask a machine that has the other for its files. */
    @Test
    void loadsNoScriptOrStyleFromItsOwnSite() throws Exception {
        String page = text(get("/"));

        assertThat(page).contains("<script").contains("<style").doesNotContain("/assets/");
        assertThat(attributes(page, "<script[^>]*\\ssrc=\"([^\"]*)\"")).isEmpty();
        assertThat(attributes(page, "<link[^>]*\\shref=\"([^\"]*)\"[^>]*>"))
                .filteredOn(address -> address.endsWith(".css") || address.endsWith(".js")).isEmpty();
        assertThat(attributes(page, "<link(?=[^>]*stylesheet)[^>]*\\shref=\"([^\"]*)\""))
                .isNotEmpty().allMatch(address -> address.startsWith("https://fonts.googleapis.com/"));
    }

    @Test
    void theIconsAndTheSharedPictureAreThere() throws Exception {
        String page = text(get("/"));

        assertThat(page)
                .contains("<meta property=\"og:image\" content=\"https://itwillf.com/og.png\"")
                .contains("<meta name=\"twitter:card\" content=\"summary_large_image\"")
                .contains("href=\"/favicon.svg\"")
                .contains("href=\"/apple-touch-icon.png\"");
        for (String path : new String[] {"/og.png", "/favicon.svg", "/apple-touch-icon.png"}) {
            var file = get(path);
            assertThat(file.statusCode()).as(path).isEqualTo(200);
            assertThat(file.headers().firstValue("Content-Type").orElse("")).as(path).startsWith("image/");
        }
    }

    @Test
    void theFileNameRedirectsToThePage() throws Exception {
        var response = get("/index.html");

        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().firstValue("Location")).contains("/");
    }

    private static List<String> attributes(String page, String pattern) {
        return Pattern.compile(pattern).matcher(page).results().map(match -> match.group(1)).toList();
    }

    private static String text(HttpResponse<byte[]> response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private static HttpResponse<byte[]> get(String path, String... headers) throws IOException, InterruptedException {
        String port = app.getEnvironment().getProperty("local.server.port");
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}

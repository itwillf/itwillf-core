package com.itwillf.scanner.archive;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

/** Fetches files over HTTP, again if that fails. Thread-safe. */
final class ArchiveFiles {

    private static final int ATTEMPTS = 5;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final Duration retryDelay;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT).build();

    /** @param retryDelay before the second attempt; it doubles with each further one */
    ArchiveFiles(Duration retryDelay) {
        this.retryDelay = retryDelay;
    }

    interface Request<T> {
        T run() throws IOException, InterruptedException;
    }

    <T> T persistently(Request<T> request) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return request.run();
            } catch (IOException e) {
                if (attempt == ATTEMPTS) {
                    throw e;
                }
                Thread.sleep(retryDelay.multipliedBy(1L << attempt - 1));
            }
        }
    }

    /** Empty if there is no such file. */
    Optional<byte[]> get(URI uri) throws IOException, InterruptedException {
        var response = http.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT).build(),
                BodyHandlers.ofByteArray());
        return switch (response.statusCode()) {
            case 200 -> Optional.of(response.body());
            case 404 -> Optional.empty();
            default -> throw new IOException("HTTP status " + response.statusCode() + " for " + uri);
        };
    }

    static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

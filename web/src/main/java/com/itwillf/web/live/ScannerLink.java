package com.itwillf.web.live;

import com.itwillf.core.feed.Changes;
import com.itwillf.core.feed.PageEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Asks the scanner for its feed: {@code GET /feed?since=N}, an answer that goes on until it is closed. */
final class ScannerLink {

    private static final Duration CONNECT_LIMIT = Duration.ofSeconds(3);
    /** Until the answer begins. */
    private static final Duration ANSWER_LIMIT = Duration.ofSeconds(8);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * One line of the feed.
     *
     * @param completeAfter after which revision no change is missing, if the changes are a reset
     * @param scannerJson the scanner's record as JSON, or null
     */
    record Line(Changes changes, long completeAfter, String scannerJson) {
    }

    /** An open feed. */
    static final class Stream implements AutoCloseable {

        private final InputStream in;
        private final BufferedReader lines;

        private Stream(InputStream in) {
            this.in = in;
            lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        }

        /** Waits for the next line. Null at the end. */
        Line next() throws IOException {
            String line = lines.readLine();
            return line == null ? null : read(line);
        }

        /** From any thread. Ends a wait for a line. */
        @Override
        public void close() {
            try {
                in.close(); // not the reader, whose lock the waiting thread holds
            } catch (IOException e) {
                // It is of no more use anyway.
            }
        }
    }

    private final URI scanner;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_LIMIT)
            .build();
    private int attempts;

    ScannerLink(String scannerUrl) {
        scanner = URI.create(scannerUrl);
        if (scanner.getHost() == null || !"http".equals(scanner.getScheme())) {
            throw new IllegalArgumentException("The scanner's address must look like http://host:port");
        }
    }

    /** @param since the revision up to which all is known, negative if nothing is */
    Stream open(long since) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(address("/feed" + (since < 0 ? "" : "?since=" + since)))
                .timeout(ANSWER_LIMIT).build();
        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("The scanner answered " + response.statusCode());
        }
        return new Stream(response.body());
    }

    /**
     * During a deploy the name stands for the old and the new scanner, and one of them may be gone
     * already. So each attempt takes the next address.
     */
    private URI address(String pathAndQuery) throws IOException {
        InetAddress[] all = InetAddress.getAllByName(scanner.getHost());
        InetAddress one = all[Math.floorMod(attempts++, all.length)];
        String host = one instanceof Inet6Address ? "[" + one.getHostAddress() + "]" : one.getHostAddress();
        String port = scanner.getPort() < 0 ? "" : ":" + scanner.getPort();
        try {
            return new URI("http://" + host + port + pathAndQuery);
        } catch (URISyntaxException e) {
            throw new IOException("Not an address: " + host, e);
        }
    }

    private static Line read(String line) {
        JsonNode json = JSON.readTree(line);
        List<PageEvent> events = new ArrayList<>();
        for (JsonNode event : json.required("events")) {
            events.add(new PageEvent(
                    UUID.fromString(event.required("id").asString()),
                    event.required("revision").asLong(),
                    Instant.parse(event.required("startedAt").asString()),
                    event.required("onPage").asBoolean(),
                    event.required("body").toString()));
        }
        JsonNode status = json.required("scanner");
        return new Line(new Changes(json.required("revision").asLong(), json.required("reset").asBoolean(), events),
                json.required("completeAfter").asLong(), status.isNull() ? null : status.toString());
    }
}

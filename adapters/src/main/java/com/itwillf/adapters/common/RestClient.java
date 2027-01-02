package com.itwillf.adapters.common;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.core.json.JsonFactory;

/** Sends GET requests that share one {@link RequestBudget}, and reads JSON answers. Thread-safe. */
public final class RestClient implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(RestClient.class.getName());
    private static final JsonFactory JSON = new JsonFactory();

    /** Reads an answer with status 200. A {@link RateLimitedException} stops all requests. */
    public interface Body<T> {
        T read(JsonParser parser, HttpHeaders headers) throws IOException;
    }

    /** How an exchange says with the status that there were too many requests. */
    public interface Limit {
        /** How long to stay away, or null if the status means something else. */
        Duration retryAfter(int status, HttpHeaders headers);
    }

    private final String exchange;
    private final URI rest;
    private final RequestBudget budget;
    private final Limit limit;
    private final Duration requestTimeout;
    private final HttpClient client;

    /** {@code exchange} is its name in messages, such as "Binance". */
    public RestClient(String exchange, URI rest, RequestBudget budget, Limit limit, Duration connectTimeout,
            Duration requestTimeout) {
        this.exchange = exchange;
        this.rest = rest;
        this.budget = budget;
        this.limit = limit;
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
    }

    /** Waits for the weight, sends the request and reads the answer. {@code what} is for messages. */
    public <T> T get(String path, int weight, String what, Body<T> reader)
            throws IOException, InterruptedException {
        budget.take(weight);
        HttpRequest request = HttpRequest.newBuilder(rest.resolve(path)).timeout(requestTimeout).build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            Duration retryAfter = limit.retryAfter(status, response.headers());
            if (retryAfter != null) {
                throw new RateLimitedException(exchange, status, retryAfter);
            }
            if (status != 200) {
                throw new IOException(exchange + " " + what + ": status " + status);
            }
            // The request timeout ends with the headers, so a stalled body needs its own.
            CompletableFuture<Void> deadline = CompletableFuture.runAsync(() -> close(body),
                    CompletableFuture.delayedExecutor(requestTimeout.toMillis(), TimeUnit.MILLISECONDS));
            try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), body)) {
                return reader.read(parser, response.headers());
            } catch (JacksonException e) {
                // Jackson wraps what the stream throws, including an interrupted read.
                for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof InterruptedException interrupted) {
                        throw interrupted;
                    }
                }
                // What is wrong with the JSON would quote the input, control characters included.
                throw new IOException(exchange + " " + what + " could not be read",
                        e instanceof StreamReadException ? null : e);
            } finally {
                deadline.cancel(false);
            }
        } catch (RateLimitedException e) {
            budget.blockedFor(e.retryAfter());
            throw e;
        }
    }

    /** Breaks off the requests that are still running, and the waits for weight. */
    @Override
    public void close() {
        budget.close();
        client.shutdownNow();
    }

    private static void close(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not abandon a stalled answer", e);
        }
    }
}

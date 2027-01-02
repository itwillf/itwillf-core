package com.itwillf.scanner.collect;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The same part for each exchange, as one bean. They close at the same time, so that a second exchange
 * does not make the shutdown longer.
 */
record PerExchange<T extends AutoCloseable>(Map<String, T> byExchange) implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PerExchange.class);

    PerExchange {
        byExchange = new LinkedHashMap<>(byExchange); // Keeps the order, which Map.copyOf does not.
    }

    T of(String exchange) {
        return byExchange.get(exchange);
    }

    /** Returns when all are closed. */
    @Override
    public void close() {
        try (ExecutorService threads = Executors.newThreadPerTaskExecutor(
                Thread.ofPlatform().name("close-", 1).daemon().factory())) {
            byExchange.forEach((exchange, part) -> threads.execute(() -> {
                try {
                    part.close();
                } catch (Exception e) {
                    log.warn("Could not close a part of {}", exchange, e);
                }
            }));
        }
    }
}

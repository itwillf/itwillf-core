package com.itwillf.store;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** Brings the schema up to date from {@code db/migration}. */
public final class Migrations {

    /** A paused database on Fly's Developer plan needs 15 to 25 seconds to wake up. */
    private static final Duration PATIENCE = Duration.ofMinutes(2);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);

    private Migrations() {
    }

    /**
     * Migrates the database at this URL. Waits up to 2 minutes for it to accept connections, and
     * lets a statement run for 10 minutes. Fails with {@link StoreException} if it stays down.
     */
    public static void run(String url) {
        run(url, PATIENCE);
    }

    static void run(String url, Duration patience) {
        try (var pool = openPool(url)) {
            awaitConnection(pool, patience);
            run(pool);
        }
    }

    /**
     * Needs two connections at once, so a pool given here must hold at least 2.
     *
     * <p>A pool from {@link Database#open} fails any statement that runs longer than its socket
     * timeout, 10 seconds. {@link #run(String)} allows slower migrations.
     */
    public static void run(DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    static HikariDataSource openPool(String url) {
        return Database.open(url, 2, Map.of("socketTimeout", "600"));
    }

    private static void awaitConnection(DataSource dataSource, Duration patience) {
        long startedAt = System.nanoTime();
        while (true) {
            try {
                dataSource.getConnection().close();
                return;
            } catch (SQLException e) {
                if (System.nanoTime() - startedAt >= patience.toNanos()) {
                    throw new StoreException(e);
                }
            }
            try {
                Thread.sleep(RETRY_DELAY);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StoreException(e);
            }
        }
    }
}

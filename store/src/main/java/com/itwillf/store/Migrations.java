package com.itwillf.store;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** Brings the schema up to date from {@code db/migration}. */
public final class Migrations {

    private Migrations() {
    }

    /**
     * Needs two connections at once, so a pool given here must hold at least 2.
     *
     * <p>A pool from {@link Database#open} fails any statement that runs longer than its socket
     * timeout, 10 seconds. To run a slower migration, open the pool with a larger {@code
     * socketTimeout} in the URL.
     */
    public static void run(DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).load().migrate();
    }
}

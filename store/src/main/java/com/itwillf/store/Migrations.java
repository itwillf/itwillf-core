package com.itwillf.store;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** Brings the schema up to date from {@code db/migration}. */
public final class Migrations {

    private Migrations() {
    }

    /** Needs two connections at once, so a pool given here must hold at least 2. */
    public static void run(DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).load().migrate();
    }
}

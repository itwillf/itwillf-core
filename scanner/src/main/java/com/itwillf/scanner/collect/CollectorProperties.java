package com.itwillf.scanner.collect;

import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Without a database URL nothing is collected. */
@ConfigurationProperties("itwillf")
record CollectorProperties(String databaseUrl, Binance binance) {

    record Binance(URI restUrl, URI streamUrl) {
    }

    /** Leaves the database URL out, because it holds the password. */
    @Override
    public String toString() {
        return "CollectorProperties[binance=" + binance + "]";
    }
}

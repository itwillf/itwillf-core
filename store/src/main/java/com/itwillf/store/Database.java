package com.itwillf.store;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.SQLExceptionOverride;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;

/**
 * Connections to the database named by a {@code postgresql://} URL, the form Fly gives.
 *
 * <p>No connection waits for ever on a server that has gone silent: connecting and logging in give
 * up after 5 seconds, a read after 10, and TCP keepalive is on. The driver's {@code
 * connectTimeout}, {@code loginTimeout}, {@code socketTimeout} and {@code tcpKeepAlive} in the
 * URL's query string override these.
 */
public final class Database {

    // Driver properties, times in seconds. The driver lets the URL's query string override them.
    private static final Map<String, String> LIMITS = Map.of(
            "connectTimeout", "5",
            "loginTimeout", "5",
            "socketTimeout", "10",
            "tcpKeepAlive", "true");

    /** The SQLState of a write that a server refuses because it only answers reads. */
    private static final String READ_ONLY = "25006";

    private Database() {
    }

    /**
     * A pool of at most {@code poolSize} connections. It opens even while the database is down,
     * and asking it for a connection then fails after a few seconds.
     */
    public static HikariDataSource open(String url, int poolSize) {
        return open(url, poolSize, Map.of());
    }

    /** {@link #open(String, int)} with other values for some of the {@link #LIMITS}. */
    static HikariDataSource open(String url, int poolSize, Map<String, String> limits) {
        Settings settings = parse(url);
        var config = new HikariConfig();
        config.setJdbcUrl(settings.jdbcUrl());
        config.setUsername(settings.user());
        config.setPassword(settings.password());
        LIMITS.forEach(config::addDataSourceProperty);
        limits.forEach(config::addDataSourceProperty);
        config.setMaximumPoolSize(poolSize);
        config.setInitializationFailTimeout(-1);
        config.setConnectionTimeout(Duration.ofSeconds(3).toMillis());
        // Hikari applies the idle timeout only to a pool that may shrink.
        config.setMinimumIdle(0);
        config.setIdleTimeout(Duration.ofMinutes(5).toMillis());
        // Fly's proxy may close connections older than 10 minutes.
        config.setMaxLifetime(Duration.ofMinutes(9).toMillis());
        config.setExceptionOverride(new ReadOnlyServers());
        return new HikariDataSource(config);
    }

    /**
     * Lets go of a connection to a server that only answers reads. After a failover that may be the
     * old one, while a new connection leads to the one that took over.
     */
    private static final class ReadOnlyServers implements SQLExceptionOverride {
        // The interface has an Override of its own.
        @java.lang.Override
        public SQLExceptionOverride.Override adjudicate(SQLException e) {
            return READ_ONLY.equals(e.getSQLState())
                    ? SQLExceptionOverride.Override.MUST_EVICT : SQLExceptionOverride.Override.CONTINUE_EVICT;
        }
    }

    /** One connection outside the pool. The caller closes it. */
    public static Connection connect(String url) throws SQLException {
        Settings settings = parse(url);
        var properties = new Properties();
        LIMITS.forEach(properties::setProperty);
        if (settings.user() != null) {
            properties.setProperty("user", settings.user());
        }
        if (settings.password() != null) {
            properties.setProperty("password", settings.password());
        }
        return DriverManager.getConnection(settings.jdbcUrl(), properties);
    }

    /** User and password are null when the URL has none. */
    record Settings(String jdbcUrl, String user, String password) {
        @Override
        public String toString() {
            return "Settings[jdbcUrl=" + jdbcUrl + ", user=" + user + "]";
        }
    }

    static Settings parse(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            // The cause is dropped on purpose: its message repeats the URL, password included.
            throw badUrl();
        }
        boolean postgres = "postgresql".equals(uri.getScheme()) || "postgres".equals(uri.getScheme());
        if (!postgres || uri.getHost() == null || uri.getPort() > 65_535) {
            throw badUrl();
        }

        String user = null;
        String password = null;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null) {
            String[] parts = userInfo.split(":", 2);
            user = decode(parts[0]);
            password = parts.length == 2 ? decode(parts[1]) : null;
        }

        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return new Settings("jdbc:postgresql://" + uri.getHost() + port + uri.getRawPath() + query, user, password);
    }

    private static String decode(String raw) {
        // URLDecoder is for form data, where + means a space. In a URL it is a plus.
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static IllegalArgumentException badUrl() {
        return new IllegalArgumentException("Database URL must look like postgresql://user:password@host:port/database");
    }
}

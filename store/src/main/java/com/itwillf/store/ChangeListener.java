package com.itwillf.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.postgresql.PGConnection;

/**
 * Waits for the store's change notifications on a connection of its own. One thread calls
 * {@link #await}; any thread may call {@link #close}.
 */
public final class ChangeListener implements AutoCloseable {

    // Fly's proxy may close connections older than 10 minutes.
    static final Duration MAX_AGE = Duration.ofMinutes(9);

    private final String url;
    private final LongSupplier nanoClock;
    private final Duration maxAge;

    // Both guarded by this. Never held while talking to the database, so close() does not wait.
    private Connection connection;
    private boolean closed;

    private long connectedAt;

    public ChangeListener(String url) {
        this(url, System::nanoTime, MAX_AGE);
    }

    ChangeListener(String url, LongSupplier nanoClock, Duration maxAge) {
        this.url = url;
        this.nanoClock = nanoClock;
        this.maxAge = maxAge;
    }

    /**
     * Waits up to {@code timeout}, at least a millisecond, for a change. Returns true when
     * notified, and also straight after connecting, because changes may have been missed. After a
     * failure the next call connects again. Throws once closed.
     *
     * <p>{@code timeout} does not cover connecting, which has the limits of {@link Database} and
     * which {@link #close} may have to sit out. The wait itself may be longer than the socket
     * timeout.
     */
    public boolean await(Duration timeout) throws SQLException {
        Connection current = current();
        try {
            if (current != null && nanoClock.getAsLong() - connectedAt >= maxAge.toNanos()) {
                current.close();
                current = null;
            }
            if (current == null || current.isClosed()) {
                connect();
                return true;
            }
            var notifications = current.unwrap(PGConnection.class).getNotifications(millis(timeout));
            current(); // throws if closed while waiting
            return notifications != null && notifications.length > 0;
        } catch (SQLException e) {
            discard(e);
            throw e;
        }
    }

    /** Ends a waiting {@link #await} with an exception. */
    @Override
    public synchronized void close() {
        closed = true;
        if (connection != null) {
            try {
                // Unlike close(), safe while another thread is reading from the connection.
                connection.abort(Runnable::run);
            } catch (SQLException e) {
                throw new StoreException(e);
            }
        }
    }

    private synchronized Connection current() throws SQLException {
        if (closed) {
            throw new SQLException("The change listener is closed");
        }
        return connection;
    }

    private void connect() throws SQLException {
        current(); // throws rather than dials if closed
        Connection opened = Database.connect(url);
        synchronized (this) {
            if (closed) {
                opened.close();
            }
            current();
            connection = opened;
        }
        try (var statement = opened.createStatement()) {
            statement.execute("listen itwillf");
        }
        connectedAt = nanoClock.getAsLong();
    }

    /** Closes the failed connection, so the next await opens another. */
    private void discard(SQLException failure) {
        Connection failed;
        synchronized (this) {
            failed = connection;
            connection = null;
        }
        if (failed != null) {
            try {
                failed.close();
            } catch (SQLException e) {
                failure.addSuppressed(e);
            }
        }
    }

    /** Never 0, which the driver takes to mean "wait for ever". */
    private static int millis(Duration timeout) {
        return (int) Math.clamp(timeout.toMillis(), 1, Integer.MAX_VALUE);
    }
}

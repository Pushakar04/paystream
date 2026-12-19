package com.paystream.reporting.projection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The row in {@code projection_lock} that keeps maintenance and live projection apart, on every
 * instance at once (phase-12 §14.1).
 *
 * <ul>
 *   <li>{@link #share()}: the first statement of every event's transaction. Shared locks don't
 *       block each other, so consumers run in parallel as before.
 *   <li>{@link Session#lockProjections()}: verify and the rebuild's tail. Granted once every
 *       consumer transaction in flight has committed; until it is released, new ones wait at their
 *       first statement, holding no lock on the read models (so {@code RENAME TABLE} isn't blocked
 *       by them). A consumer that waits longer than {@code innodb_lock_wait_timeout} (50 s) gets a
 *       lock-wait error, which the error handler retries like any database trouble.
 * </ul>
 *
 * <p>Why not Kafka's {@code pause()}: it pauses only the instance that received the call.
 */
@Component
public class ProjectionLock {

    static final String SHARE = "SELECT id FROM projection_lock WHERE id = 1 FOR SHARE";
    static final String EXCLUSIVE = "SELECT id FROM projection_lock WHERE id = 1 FOR UPDATE";

    private final JdbcTemplate jdbc;
    private final DataSource dataSource;

    public ProjectionLock(JdbcTemplate jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    /** Shares the lock until the current transaction ends. */
    public void share() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "ProjectionLock.share must run inside the projection transaction");
        }
        jdbc.queryForObject(SHARE, Integer.class);
    }

    /**
     * A connection of its own for one maintenance run (verify or rebuild). It runs nothing but lock
     * statements: the work happens on other connections.
     */
    public Session open() {
        try {
            return new Session(dataSource.getConnection());
        } catch (SQLException e) {
            throw new IllegalStateException("No connection for projection maintenance", e);
        }
    }

    /**
     * Holds the maintenance claim (a named lock: one run at a time, across instances) and, while
     * {@link #lockProjections()} is in effect, the exclusive row lock. Closing releases both.
     */
    public static final class Session implements AutoCloseable {

        static final String NAME = "'paystream_reporting_projection_maintenance'";
        static final String CLAIM = "SELECT GET_LOCK(" + NAME + ", 0)";
        static final String RELEASE = "SELECT RELEASE_LOCK(" + NAME + ")";

        private final Connection connection;
        private boolean claimed;
        private boolean closed;

        Session(Connection connection) {
            this.connection = connection;
        }

        /** True if no other maintenance run holds the claim; it is kept until {@link #close()}. */
        public boolean claim() {
            try (PreparedStatement s = connection.prepareStatement(CLAIM);
                    ResultSet rs = s.executeQuery()) {
                claimed = rs.next() && rs.getInt(1) == 1;
                return claimed;
            } catch (SQLException e) {
                throw new IllegalStateException("Could not claim projection maintenance", e);
            }
        }

        /** Waits for the consumer transactions in flight, then holds new ones back. */
        public void lockProjections() {
            try {
                connection.setAutoCommit(false);
                try (PreparedStatement s = connection.prepareStatement(EXCLUSIVE)) {
                    s.executeQuery().close();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Could not take the projection lock", e);
            }
        }

        /** Lets the consumers go on (the claim stays). */
        public void unlockProjections() {
            try {
                connection.rollback(); // the holder changed nothing
                connection.setAutoCommit(true);
            } catch (SQLException e) {
                throw new IllegalStateException("Could not release the projection lock", e);
            }
        }

        /**
         * Releases the row lock and the claim. Explicitly: the pool keeps the physical connection
         * open, and a named lock lives as long as the MySQL session, not the borrowed connection.
         */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                    connection.setAutoCommit(true);
                }
                if (claimed) {
                    try (PreparedStatement s = connection.prepareStatement(RELEASE)) {
                        s.executeQuery().close();
                    }
                }
            } catch (SQLException e) {
                // A broken connection: MySQL drops its locks when the session ends.
                try {
                    connection.abort(Runnable::run);
                } catch (SQLException ignored) {
                    // already gone
                }
            }
            try {
                connection.close();
            } catch (SQLException ignored) {
                // nothing more to release
            }
        }
    }
}

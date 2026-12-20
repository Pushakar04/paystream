package com.paystream.common.error;

import java.sql.SQLException;
import java.util.Set;

/**
 * Is a failure "the database can't do it right now", so the same work will succeed later? (Phase
 * 11, P11-7 and F11-n.) One answer for every caller: the HTTP error handler (503 + {@code
 * Retry-After} instead of 500) and the Kafka consumers (retry the record instead of parking it in
 * the dead-letter topic).
 *
 * <p>Matched by class name over the whole cause chain and each class's superclasses: this module
 * has no Spring dependency, and the cause chain matters. When a connection is reset in the middle
 * of a transaction, the statement fails with {@code RecoverableDataAccessException}, then the
 * rollback fails on the dead connection and Spring throws <em>that</em> instead ("Application
 * exception overridden by rollback exception"): a {@code TransactionSystemException} caused by a
 * plain {@code SQLException("Connection is closed")} from Hikari: no SQLState, nothing telling. The
 * original failure is kept in {@code TransactionSystemException.getApplicationException()}, so that
 * is judged too. Found by the F11-n fault test.
 *
 * <p>When the connection breaks during COMMIT instead, the work had succeeded, the rollback fails
 * the same way, and Spring throws the rollback failure <em>without</em> an application exception
 * (it only logs "Commit exception overridden by rollback exception"). A {@code
 * TransactionSystemException} with no application exception is therefore temporary: nothing in the
 * work failed. Found in Phase 14 while making the fault ITs reliable.
 *
 * <p>{@link SQLException}s are also judged by their SQLState: class {@code 08} is the SQL
 * standard's "connection exception" (08S01 communication link failure, 08003 connection does not
 * exist, 08001 unable to connect), for driver exceptions that reach here untranslated.
 */
public final class TemporaryFailures {

    /** The types, by name. A subclass counts. */
    public static final Set<String> TYPES =
            Set.of(
                    // Spring: lock wait, deadlock, optimistic lock, query timeout
                    "org.springframework.dao.TransientDataAccessException",
                    // Spring: no connection (CannotGetJdbcConnectionException)
                    "org.springframework.dao.DataAccessResourceFailureException",
                    // Spring: the connection broke during a statement
                    "org.springframework.dao.RecoverableDataAccessException",
                    // Spring: no connection when the transaction begins (JPA, JDBC)
                    "org.springframework.transaction.CannotCreateTransactionException",
                    // JDBC: pool timeout (Hikari), query timeout
                    "java.sql.SQLTransientException",
                    // JDBC: the connection broke
                    "java.sql.SQLRecoverableException",
                    // JDBC: the connection is closed, e.g. a rollback after a reset
                    "java.sql.SQLNonTransientConnectionException");

    /** SQLState class "connection exception" (ISO/IEC 9075, also used by MySQL and Hikari). */
    static final String CONNECTION_EXCEPTION_CLASS = "08";

    private static final String TRANSACTION_SYSTEM_EXCEPTION =
            "org.springframework.transaction.TransactionSystemException";

    private TemporaryFailures() {}

    /** The first exception in the cause chain that is temporary, or null. */
    public static Throwable cause(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql
                    && sql.getSQLState() != null
                    && sql.getSQLState().startsWith(CONNECTION_EXCEPTION_CLASS)) {
                return t;
            }
            for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
                if (TYPES.contains(c.getName())) {
                    return t;
                }
            }
            if (isTransactionSystemException(t)) {
                Throwable original = applicationException(t);
                if (original == null) {
                    // No application exception: the work itself succeeded and the transaction
                    // machinery failed (COMMIT broke, then the rollback failed on the closed
                    // connection; Spring only logs the commit failure). Phase 14 finding. The
                    // record is fine; if the commit did reach the database, the retry is
                    // de-duplicated by the consumer's inbox.
                    return t;
                }
                if (original != t) {
                    Throwable found = cause(original);
                    if (found != null) {
                        return found;
                    }
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    /** Spring's {@code TransactionSystemException} or a subclass, by name. */
    private static boolean isTransactionSystemException(Throwable t) {
        for (Class<?> c = t.getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals(TRANSACTION_SYSTEM_EXCEPTION)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The exception a failed rollback replaced ({@code getApplicationException()}), or null. By
     * reflection: this module has no Spring dependency.
     */
    private static Throwable applicationException(Throwable t) {
        try {
            return (Throwable) t.getClass().getMethod("getApplicationException").invoke(t);
        } catch (ReflectiveOperationException | ClassCastException e) {
            return null;
        }
    }

    public static boolean isTemporary(Throwable failure) {
        return cause(failure) != null;
    }
}

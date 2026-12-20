package com.paystream.reporting.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.paystream.common.error.TemporaryFailures;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Found while making the Phase 11 fault ITs reliable (Phase 14): the connection breaks during
 * COMMIT, after the listener's work succeeded. Spring then rolls back, the rollback fails on the
 * connection Hikari has already closed ({@code SQLException("Connection is closed")}, no SQLState),
 * and Spring throws that rollback failure. The commit failure is only logged ("Commit exception
 * overridden by rollback exception"), not attached. Before the fix the classifier saw a plain
 * SQLException and dead-lettered a good event.
 *
 * <p>Real {@link JdbcTransactionManager}, connection stubbed the way the driver and Hikari behave.
 */
class CommitFailureTest {

    @Test
    void aConnectionThatBreaksDuringCommitIsATemporaryFailure() {
        TransactionTemplate tx =
                new TransactionTemplate(new JdbcTransactionManager(dataSource(false)));

        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(status -> {}));

        assertThat(thrown).as("what reaches the Kafka error handler").isNotNull();
        assertThat(TemporaryFailures.isTemporary(thrown))
                .as(
                        "the work succeeded and the commit broke: retry, never dead-letter (%s)",
                        thrown)
                .isTrue();
    }

    @Test
    void aBugInTheWorkStaysABugWhenTheRollbackFailsToo() {
        // the connection died meanwhile, so the rollback fails: Spring keeps the bug as the
        // application exception of the TransactionSystemException it throws
        TransactionTemplate tx =
                new TransactionTemplate(new JdbcTransactionManager(dataSource(true)));

        Throwable thrown =
                catchThrowable(() ->
                        tx.executeWithoutResult(status -> {
                            throw new IllegalStateException("bug");
                        }));

        assertThat(thrown)
                .isInstanceOf(org.springframework.transaction.TransactionSystemException.class);
        assertThat(TemporaryFailures.isTemporary(thrown)).as("%s", thrown).isFalse();
    }

    /**
     * A connection whose COMMIT breaks (driver: 08S01) and which is closed afterwards (Hikari);
     * with {@code deadAlready} its rollback fails from the start.
     */
    private static DataSource dataSource(boolean deadAlready) {
        boolean[] broken = {deadAlready};
        Connection connection =
                (Connection)
                        Proxy.newProxyInstance(
                                CommitFailureTest.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (proxy, method, args) ->
                                        switch (method.getName()) {
                                            case "commit" -> {
                                                broken[0] = true;
                                                throw new SQLRecoverableException(
                                                        "Communications link failure", "08S01");
                                            }
                                            case "rollback" -> {
                                                if (broken[0]) {
                                                    throw new SQLException("Connection is closed");
                                                }
                                                yield null;
                                            }
                                            case "getAutoCommit" -> true;
                                            case "isClosed" -> broken[0];
                                            case "isReadOnly" -> false;
                                            case "getTransactionIsolation" ->
                                                    Connection.TRANSACTION_READ_COMMITTED;
                                            case "unwrap", "getWarnings" -> null;
                                            case "isWrapperFor" -> false;
                                            case "hashCode" -> System.identityHashCode(proxy);
                                            case "equals" -> proxy == args[0];
                                            case "toString" -> "stub connection";
                                            default -> null;
                                        });
        return (DataSource)
                Proxy.newProxyInstance(
                        CommitFailureTest.class.getClassLoader(),
                        new Class<?>[] {DataSource.class},
                        (proxy, method, args) ->
                                switch (method.getName()) {
                                    case "getConnection" -> connection;
                                    case "hashCode" -> System.identityHashCode(proxy);
                                    case "equals" -> proxy == args[0];
                                    case "toString" -> "stub data source";
                                    default -> null;
                                });
    }
}

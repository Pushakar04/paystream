package com.paystream.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionSystemException;

/** Which failures mean "the database can't do it right now" (P11-7, F11-n). */
class TemporaryFailuresTest {

    @Test
    void aSubclassOfATemporaryTypeCounts() {
        // SQLTimeoutException extends SQLTransientException: a query timeout
        SQLTimeoutException timeout = new SQLTimeoutException("statement timed out");
        assertThat(TemporaryFailures.cause(timeout)).isSameAs(timeout);
    }

    @Test
    void theCauseChainIsWalked() {
        SQLTransientConnectionException pool = new SQLTransientConnectionException("no connection");
        RuntimeException wrapped =
                new RuntimeException("outer", new IllegalStateException("middle", pool));
        assertThat(TemporaryFailures.cause(wrapped)).isSameAs(pool);
    }

    @Test
    void recoverableCounts() {
        SQLRecoverableException lost = new SQLRecoverableException("connection lost");
        assertThat(TemporaryFailures.cause(new RuntimeException(lost))).isSameAs(lost);
    }

    /** F11-n: what a reset mid-transaction really throws once the rollback has failed too. */
    @Test
    void aClosedConnectionUnderARollbackFailureCounts() {
        SQLNonTransientConnectionException closed =
                new SQLNonTransientConnectionException(
                        "No operations allowed after connection closed.");
        RuntimeException rollbackFailed =
                new RuntimeException("Could not roll back JDBC transaction", closed);
        assertThat(TemporaryFailures.cause(rollbackFailed)).isSameAs(closed);
        assertThat(TemporaryFailures.isTemporary(rollbackFailed)).isTrue();
    }

    /**
     * F11-n as it really happened: the statement broke, then the rollback failed with Hikari's
     * plain "Connection is closed" (no SQLState) and Spring threw that instead. The original is the
     * application exception.
     */
    @Test
    void aFailedRollbackIsJudgedByTheFailureItReplaced() {
        SQLRecoverableException broke = new SQLRecoverableException("Communications link failure");
        TransactionSystemException rollbackFailed =
                new TransactionSystemException(
                        "JDBC rollback failed", new SQLException("Connection is closed"), broke);
        assertThat(TemporaryFailures.cause(rollbackFailed)).isSameAs(broke);

        TransactionSystemException afterABug =
                new TransactionSystemException(
                        "JDBC rollback failed",
                        new SQLException("Connection is closed"),
                        new IllegalStateException("bug"));
        assertThat(TemporaryFailures.isTemporary(afterABug))
                .as("a bug stays a bug, even if the rollback failed afterwards")
                .isFalse();
    }

    /**
     * Phase 14: the connection broke during COMMIT (the work had succeeded); the rollback then
     * failed on the closed connection and Spring threw that, with no application exception.
     */
    @Test
    void aRollbackFailureAfterACommitFailureCounts() {
        TransactionSystemException commitThenRollbackFailed =
                new TransactionSystemException(
                        "JDBC rollback failed", new SQLException("Connection is closed"), null);
        assertThat(TemporaryFailures.cause(commitThenRollbackFailed))
                .isSameAs(commitThenRollbackFailed);
        assertThat(TemporaryFailures.isTemporary(commitThenRollbackFailed)).isTrue();
    }

    @Test
    void aClosedConnectionOutsideATransactionFailureIsNot() {
        // the same Hikari message without the transaction context tells nothing
        assertThat(
                        TemporaryFailures.isTemporary(
                                new RuntimeException(
                                        "wrapped", new SQLException("Connection is closed"))))
                .isFalse();
    }

    @Test
    void driverConnectionErrorsCountByTheirSqlState() {
        assertThat(TemporaryFailures.isTemporary(new SQLException("link failure", "08S01")))
                .isTrue();
        assertThat(TemporaryFailures.isTemporary(new SQLException("does not exist", "08003")))
                .isTrue();
        // other classes are not: 23000 integrity constraint, 42000 syntax, none at all
        assertThat(TemporaryFailures.isTemporary(new SQLException("duplicate", "23000"))).isFalse();
        assertThat(TemporaryFailures.isTemporary(new SQLException("syntax", "42000"))).isFalse();
        assertThat(TemporaryFailures.isTemporary(new SQLException("no state"))).isFalse();
    }

    @Test
    void aBadLoginIsNotTemporary() {
        // also a SQLNonTransientException, but about credentials, not the connection
        assertThat(
                        TemporaryFailures.isTemporary(
                                new SQLInvalidAuthorizationSpecException("denied")))
                .isFalse();
    }

    @Test
    void ordinaryFailuresDoNot() {
        assertThat(TemporaryFailures.cause(new SQLException("constraint"))).isNull();
        assertThat(TemporaryFailures.cause(new IllegalStateException("bug"))).isNull();
        assertThat(TemporaryFailures.cause(null)).isNull();
    }

    @Test
    void theSpringTypesAreNamedExactly() {
        // names, not types: a typo would silently turn an outage back into 500s
        assertThat(TemporaryFailures.TYPES)
                .contains(
                        "org.springframework.dao.TransientDataAccessException",
                        "org.springframework.dao.DataAccessResourceFailureException",
                        "org.springframework.transaction.CannotCreateTransactionException",
                        "org.springframework.dao.RecoverableDataAccessException");
    }
}

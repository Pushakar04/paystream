package com.paystream.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;

/** Which failures mean "the database can't do it right now" (P11-7). */
class TemporaryCauseTest {

    @Test
    void aSubclassOfATemporaryTypeCounts() {
        // SQLTimeoutException extends SQLTransientException: a query timeout
        SQLTimeoutException timeout = new SQLTimeoutException("statement timed out");
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(timeout)).isSameAs(timeout);
    }

    @Test
    void theCauseChainIsWalked() {
        SQLTransientConnectionException pool = new SQLTransientConnectionException("no connection");
        RuntimeException wrapped =
                new RuntimeException("outer", new IllegalStateException("middle", pool));
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(wrapped)).isSameAs(pool);
    }

    @Test
    void recoverableCounts() {
        SQLRecoverableException lost = new SQLRecoverableException("connection lost");
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(new RuntimeException(lost)))
                .isSameAs(lost);
    }

    @Test
    void ordinaryFailuresDoNot() {
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(new SQLException("constraint")))
                .isNull();
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(new IllegalStateException("bug")))
                .isNull();
        assertThat(ProblemDetailsExceptionHandler.temporaryCause(null)).isNull();
    }

    @Test
    void theSpringTypesAreNamedExactly() {
        // names, not types: a typo would silently turn an outage back into 500s
        assertThat(ProblemDetailsExceptionHandler.TEMPORARY)
                .contains(
                        "org.springframework.dao.TransientDataAccessException",
                        "org.springframework.dao.DataAccessResourceFailureException",
                        "org.springframework.transaction.CannotCreateTransactionException");
    }
}

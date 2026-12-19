package com.paystream.security.ops;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** How an HTTP status becomes the audit outcome (phase-13 §4.3). */
class OperatorAuditTest {

    @ParameterizedTest
    @CsvSource({
        "200, ok",
        "204, ok",
        "400, rejected",
        "404, rejected",
        "409, rejected",
        "401, refused",
        "403, refused",
        "500, failed",
        "503, failed"
    })
    void outcomes(int status, String outcome) {
        assertThat(OperatorAudit.outcome(status)).isEqualTo(outcome);
    }
}

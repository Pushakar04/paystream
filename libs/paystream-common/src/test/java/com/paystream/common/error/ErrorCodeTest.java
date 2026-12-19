package com.paystream.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ErrorCodeTest {

    @Test
    void slugIsKebabCase() {
        assertThat(ErrorCode.IDEMPOTENCY_KEY_REUSED.slug()).isEqualTo("idempotency-key-reused");
    }

    @Test
    void mapsFrameworkStatuses() {
        assertThat(ErrorCode.fromHttpStatus(404)).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(ErrorCode.fromHttpStatus(405)).isEqualTo(ErrorCode.METHOD_NOT_ALLOWED);
        assertThat(ErrorCode.fromHttpStatus(413)).isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE);
        assertThat(ErrorCode.fromHttpStatus(431)).isEqualTo(ErrorCode.REQUEST_HEADERS_TOO_LARGE);
        assertThat(ErrorCode.fromHttpStatus(418)).isEqualTo(ErrorCode.BAD_REQUEST);
        assertThat(ErrorCode.fromHttpStatus(502)).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    @Test
    void everyCodeHasAnErrorStatus() {
        for (ErrorCode code : ErrorCode.values()) {
            assertThat(code.httpStatus()).isBetween(400, 599);
        }
    }
}

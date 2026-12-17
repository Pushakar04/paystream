package com.paystream.gateway.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatusCode;

/** P11-9: which backend answers count against its breaker. */
class BackendBreakerFilterTest {

    @Test
    void serverFailuresCount() {
        for (int s : new int[] {500, 502, 504}) {
            assertThat(BackendBreakerFilter.failure(HttpStatusCode.valueOf(s)))
                    .as("%d", s)
                    .isTrue();
        }
    }

    @Test
    void clientErrorsAndDeliberate503sDoNot() {
        for (int s : new int[] {200, 201, 400, 401, 404, 409, 422, 429, 501, 503}) {
            assertThat(BackendBreakerFilter.failure(HttpStatusCode.valueOf(s)))
                    .as("%d", s)
                    .isFalse();
        }
        assertThat(BackendBreakerFilter.failure(null)).isFalse();
    }
}

package com.paystream.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/** P11-8: when confirms, captures and refunds are refused. */
class LoadShedderTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private LoadShedder shedder(boolean enabled) {
        return new LoadShedder(
                jdbc,
                new SheddingProperties(
                        enabled,
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(30)),
                meters);
    }

    private void oldestPending(Long... micros) {
        when(jdbc.queryForList(anyString(), eq(Long.class))).thenReturn(List.of(micros));
    }

    @Test
    void acceptsUntilMeasured() {
        LoadShedder s = shedder(true);
        assertThat(s.shedding()).isFalse();
        assertThat(meters.get("paystream.shedding.outbox.age").gauge().value()).isNaN();
    }

    @Test
    void anEmptyOutboxIsAgeZero() {
        LoadShedder s = shedder(true);
        oldestPending();
        s.refresh();
        assertThat(s.shedding()).isFalse();
        assertThat(meters.get("paystream.shedding.outbox.age").gauge().value()).isZero();
    }

    @Test
    void exactlyAtTheThresholdStillAccepts() {
        LoadShedder s = shedder(true);
        oldestPending(300_000_000L); // 5 min
        s.refresh();
        assertThat(s.shedding()).isFalse();
        assertThatCode(() -> s.requireAccepting("confirm")).doesNotThrowAnyException();
    }

    @Test
    void pastTheThresholdRefusesWith503AndRetryAfter() {
        LoadShedder s = shedder(true);
        oldestPending(301_000_000L);
        s.refresh();

        PaystreamException e =
                catchThrowableOfType(PaystreamException.class, () -> s.requireAccepting("refund"));

        assertThat(e.errorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        assertThat(e.retryAfter()).contains(Duration.ofSeconds(30));
        assertThat(e.getMessage()).contains("Idempotency-Key");
        assertThat(meters.counter("paystream.shedding.rejected", "operation", "refund").count())
                .isOne();
        assertThat(meters.get("paystream.shedding.active").gauge().value()).isOne();
    }

    @Test
    void acceptsAgainOnceTheOutboxDrains() {
        LoadShedder s = shedder(true);
        oldestPending(900_000_000L);
        s.refresh();
        assertThat(s.shedding()).isTrue();

        oldestPending();
        s.refresh();

        assertThat(s.shedding()).isFalse();
        assertThat(meters.get("paystream.shedding.active").gauge().value()).isZero();
    }

    @Test
    void aFailedCheckKeepsTheLastAnswer() {
        LoadShedder s = shedder(true);
        oldestPending(900_000_000L);
        s.refresh();
        when(jdbc.queryForList(anyString(), eq(Long.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatCode(s::refresh).doesNotThrowAnyException();
        assertThat(s.shedding()).isTrue();
    }

    @Test
    void disabledNeverRefusesAndNeverQueries() {
        LoadShedder s = shedder(false);
        when(jdbc.queryForList(anyString(), eq(Long.class)))
                .thenThrow(new AssertionError("must not query"));
        s.refresh();
        assertThatCode(() -> s.requireAccepting("confirm")).doesNotThrowAnyException();
    }

    @Test
    void aClockSkewNegativeAgeCountsAsZero() {
        LoadShedder s = shedder(true);
        oldestPending(-5_000_000L);
        s.refresh();
        assertThat(meters.get("paystream.shedding.outbox.age").gauge().value()).isZero();
    }
}

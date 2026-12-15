package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OutboxPropertiesTest {

    private static OutboxProperties with(int batch, Duration ttl, Duration attempt, String id) {
        return new OutboxProperties(
                true,
                Duration.ofMillis(100),
                batch,
                ttl,
                attempt,
                Duration.ofMillis(200),
                Duration.ofSeconds(5),
                Duration.ofDays(7),
                1000,
                100,
                Duration.ofHours(1),
                Duration.ofSeconds(5),
                id,
                null);
    }

    @Test
    void defaultsAreTheDesignValues() {
        OutboxProperties p = OutboxProperties.defaults("x");
        assertThat(p.pollInterval()).isEqualTo(Duration.ofMillis(100));
        assertThat(p.batchSize()).isEqualTo(200);
        assertThat(p.leaseTtl()).isEqualTo(Duration.ofSeconds(10));
        assertThat(p.retention()).isEqualTo(Duration.ofDays(7));
        assertThat(p.producer()).isEqualTo(Map.of());
    }

    @Test
    void aMissingInstanceIdGetsAUniqueOne() {
        String a = with(200, Duration.ofSeconds(10), Duration.ofSeconds(3), null).instanceId();
        String b = with(200, Duration.ofSeconds(10), Duration.ofSeconds(3), " ").instanceId();
        assertThat(a).isNotBlank().isNotEqualTo(b);
        assertThat(a.length()).isLessThanOrEqualTo(100);
    }

    @Test
    void aLeaderMustBeAbleToMissOneRenewal() {
        assertThatThrownBy(() -> with(200, Duration.ofSeconds(10), Duration.ofSeconds(5), "x"))
                .hasMessageContaining("lease-attempt-interval");
    }

    @Test
    void batchSizeIsBounded() {
        assertThatThrownBy(() -> with(0, Duration.ofSeconds(10), Duration.ofSeconds(3), "x"))
                .hasMessageContaining("batch-size");
        assertThatThrownBy(() -> with(1001, Duration.ofSeconds(10), Duration.ofSeconds(3), "x"))
                .hasMessageContaining("batch-size");
    }
}

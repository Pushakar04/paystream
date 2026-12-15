package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void doublesFromTheMinimumAndStopsAtTheCap() {
        Backoff top = new Backoff(Duration.ofMillis(200), Duration.ofSeconds(5), () -> 0.999_999);
        assertThat(top.next()).isBetween(Duration.ofMillis(199), Duration.ofMillis(200));
        assertThat(top.next()).isBetween(Duration.ofMillis(399), Duration.ofMillis(400));
        assertThat(top.next()).isBetween(Duration.ofMillis(799), Duration.ofMillis(800));
        for (int i = 0; i < 100; i++) {
            assertThat(top.next()).isLessThanOrEqualTo(Duration.ofSeconds(5));
        }
    }

    @Test
    void jitterNeverGoesBelowHalfTheStep() {
        Backoff bottom = new Backoff(Duration.ofMillis(200), Duration.ofSeconds(5), () -> 0.0);
        assertThat(bottom.next()).isEqualTo(Duration.ofMillis(100));
        assertThat(bottom.next()).isEqualTo(Duration.ofMillis(200));
    }

    @Test
    void resetStartsOver() {
        Backoff b = new Backoff(Duration.ofMillis(200), Duration.ofSeconds(5), () -> 0.0);
        b.next();
        b.next();
        b.next();
        b.reset();
        assertThat(b.next()).isEqualTo(Duration.ofMillis(100));
    }
}

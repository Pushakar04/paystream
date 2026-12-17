package com.paystream.notification.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

class RetryScheduleTest {

    /** The production table (application.yml, design §2.6). */
    static final List<Duration> TABLE =
            List.of(
                    Duration.ofSeconds(30),
                    Duration.ofMinutes(2),
                    Duration.ofMinutes(10),
                    Duration.ofMinutes(30),
                    Duration.ofHours(1),
                    Duration.ofHours(3),
                    Duration.ofHours(6),
                    Duration.ofHours(12),
                    Duration.ofHours(24),
                    Duration.ofHours(24));

    static final Instant T0 = Instant.parse("2026-12-17T10:00:00Z");

    @Test
    void elevenAttemptsOverAboutSeventyOneHoursThenDead() {
        RetrySchedule s = new RetrySchedule(TABLE, 0);
        assertThat(s.maxAttempts()).isEqualTo(11);
        // the blueprint said "about 72 h" but its own list summed to 46.4 h (§2.6)
        assertThat(s.span()).isEqualTo(Duration.ofHours(70).plusMinutes(42).plusSeconds(30));
        Instant t = T0;
        for (int attempt = 1; attempt <= 10; attempt++) {
            Instant next = s.next(attempt, t, () -> 0.5).orElseThrow();
            assertThat(Duration.between(t, next))
                    .as("after attempt " + attempt)
                    .isEqualTo(TABLE.get(attempt - 1));
            t = next;
        }
        assertThat(s.next(11, t, () -> 0.5)).isEmpty();
        assertThat(s.next(12, t, () -> 0.5)).isEmpty();
    }

    @Property(tries = 2000)
    void jitterStaysWithinTenPercent(
            @ForAll @IntRange(min = 1, max = 10) int attempt,
            @ForAll @DoubleRange(min = 0, max = 1, maxIncluded = false) double random) {
        RetrySchedule s = new RetrySchedule(TABLE, 0.1);
        Duration wait = Duration.between(T0, s.next(attempt, T0, () -> random).orElseThrow());
        long base = TABLE.get(attempt - 1).toMillis();
        assertThat(wait.toMillis()).isBetween(Math.round(base * 0.9), Math.round(base * 1.1));
    }

    @Test
    void jitterSpreadsBothWays() {
        RetrySchedule s = new RetrySchedule(TABLE, 0.1);
        assertThat(Duration.between(T0, s.next(1, T0, () -> 0.0).orElseThrow()))
                .isEqualTo(Duration.ofSeconds(27));
        assertThat(Duration.between(T0, s.next(1, T0, () -> 0.999999).orElseThrow()).toMillis())
                .isEqualTo(33_000);
    }

    @Test
    void invalidTables() {
        assertThatThrownBy(() -> new RetrySchedule(List.of(), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetrySchedule(List.of(Duration.ZERO), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetrySchedule(TABLE, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetrySchedule(TABLE, 0).next(0, T0, () -> 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

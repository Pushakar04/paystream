package com.paystream.reporting.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class LocalDaysTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalDate DEC_2 = LocalDate.of(2026, 12, 2);

    @Test
    void anIstDayStartsAt1830UtcTheDayBefore() {
        assertThat(LocalDays.start(DEC_2, IST)).isEqualTo(Instant.parse("2026-12-01T18:30:00Z"));
        assertThat(LocalDays.dayOf(Instant.parse("2026-12-01T18:29:59Z"), IST))
                .isEqualTo(DEC_2.minusDays(1));
        assertThat(LocalDays.dayOf(Instant.parse("2026-12-01T18:30:00Z"), IST)).isEqualTo(DEC_2);
        // the last bucket of 1 Dec IST starts at 18:15 UTC and is wholly in 1 Dec
        assertThat(LocalDays.dayOf(Instant.parse("2026-12-01T18:15:00Z"), IST))
                .isEqualTo(DEC_2.minusDays(1));
    }

    @Test
    void dstDaysAre23And25HoursLong() {
        ZoneId ny = ZoneId.of("America/New_York");
        LocalDate springForward = LocalDate.of(2026, 3, 8);
        LocalDate fallBack = LocalDate.of(2026, 11, 1);
        assertThat(
                        Duration.between(
                                LocalDays.start(springForward, ny),
                                LocalDays.start(springForward.plusDays(1), ny)))
                .hasHours(23);
        assertThat(
                        Duration.between(
                                LocalDays.start(fallBack, ny),
                                LocalDays.start(fallBack.plusDays(1), ny)))
                .hasHours(25);
        assertThat(LocalDays.alignsWithBuckets(springForward, fallBack, ny)).isTrue();
    }

    @Test
    void onlyQuarterHourOffsetsAlignWithBuckets() {
        assertThat(LocalDays.alignsWithBuckets(DEC_2, DEC_2, IST)).isTrue();
        assertThat(LocalDays.alignsWithBuckets(DEC_2, DEC_2, ZoneId.of("Asia/Kathmandu")))
                .isTrue(); // +05:45
        assertThat(LocalDays.alignsWithBuckets(DEC_2, DEC_2, ZoneId.of("+05:37"))).isFalse();
        LocalDate y1971 = LocalDate.of(1971, 6, 1);
        assertThat(LocalDays.alignsWithBuckets(y1971, y1971, ZoneId.of("Africa/Monrovia")))
                .isFalse(); // -00:44:30 until 1972
        // 7 Jan 1972 began at 00:44:30 UTC (the old offset); from 8 Jan it is plain UTC
        ZoneId monrovia = ZoneId.of("Africa/Monrovia");
        assertThat(
                        LocalDays.alignsWithBuckets(
                                LocalDate.of(1972, 1, 7), LocalDate.of(1972, 1, 7), monrovia))
                .isFalse();
        assertThat(
                        LocalDays.alignsWithBuckets(
                                LocalDate.of(1972, 1, 8), LocalDate.of(1972, 1, 9), monrovia))
                .isTrue();
    }

    @Test
    void betweenIncludesBothEnds() {
        assertThat(LocalDays.between(DEC_2, DEC_2.plusDays(2))).hasSize(3).startsWith(DEC_2);
        assertThat(LocalDays.between(DEC_2, DEC_2)).containsExactly(DEC_2);
    }
}

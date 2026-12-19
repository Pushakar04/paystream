package com.paystream.reporting.query;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Local calendar days over UTC 15-minute buckets (phase-12 P12-3, §2.6).
 *
 * <p>{@code merchant_stats_15m} is bucketed in UTC. A day in Asia/Kolkata (UTC+05:30) runs from
 * 18:30 UTC to 18:30 UTC: a boundary on a quarter hour, so every bucket falls wholly inside one
 * local day and adding buckets up gives exact days. That holds only while the zone's offset is a
 * whole number of quarter hours at every day boundary: true for every zone in use today (+05:45
 * Nepal included), false for some historical local mean times (Asia/Kolkata before 1942 was
 * +05:53:20). Such a range is refused rather than answered with numbers that are a little wrong.
 *
 * <p>A day is not always 24 hours: a DST change makes it 23 or 25, and {@link
 * LocalDate#atStartOfDay(ZoneId)} also handles zones whose midnight is skipped.
 */
public final class LocalDays {

    static final long QUARTER_HOUR_SECONDS = Duration.ofMinutes(15).toSeconds();

    private LocalDays() {}

    /** Every date from {@code from} to {@code to}, both included. */
    public static List<LocalDate> between(LocalDate from, LocalDate to) {
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            days.add(d);
        }
        return days;
    }

    /** The first instant of {@code day} in {@code zone}. */
    public static Instant start(LocalDate day, ZoneId zone) {
        return day.atStartOfDay(zone).toInstant();
    }

    /** The local day a bucket (or any instant) belongs to. */
    public static LocalDate dayOf(Instant instant, ZoneId zone) {
        return instant.atZone(zone).toLocalDate();
    }

    /**
     * True when every day boundary from {@code from} to the end of {@code to} is on a UTC quarter
     * hour, i.e. buckets add up to exact local days.
     */
    public static boolean alignsWithBuckets(LocalDate from, LocalDate to, ZoneId zone) {
        for (LocalDate d = from; !d.isAfter(to.plusDays(1)); d = d.plusDays(1)) {
            if (start(d, zone).getEpochSecond() % QUARTER_HOUR_SECONDS != 0) {
                return false;
            }
        }
        return true;
    }
}

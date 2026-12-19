package com.paystream.reporting.query;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.reporting.ReportingProperties;
import com.paystream.reporting.query.StatsStore.Bucket;
import com.paystream.security.Caller;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;

/**
 * {@code GET /v1/reports/summary} (phase-12 §5.1, §2.6, P12-11): per currency, one entry per local
 * day of the merchant's time zone, from the 15-minute buckets.
 *
 * <ul>
 *   <li>Days are in business time ({@code occurred_at}), not arrival time, so a replay or a late
 *       event lands on the day it happened.
 *   <li>Every day in the range is listed, with zeros when nothing happened: a chart needs them.
 *   <li>One series per currency: INR and USD are never added up.
 *   <li>{@code authorization_success_rate} = authorized ÷ (authorized + declined + failed), {@code
 *       null} on a day with no outcome (not 0: "no data" is not "all failed").
 *   <li>{@code net_amount} = captured − refunded − fees.
 * </ul>
 */
@Service
public class SummaryReport {

    static final LocalDate EARLIEST = LocalDate.of(1970, 1, 1);
    static final LocalDate LATEST = LocalDate.of(9998, 12, 31);

    /** Raw query parameters, as received. */
    public record Request(
            String from, String to, String granularity, String timezone, Boolean livemode) {}

    public record Summary(
            boolean livemode,
            ZoneId timezone,
            String granularity,
            LocalDate from,
            LocalDate to,
            List<Series> series) {}

    public record Series(String currency, List<Day> days) {}

    public record Day(
            LocalDate date,
            long paymentsCreated,
            long authorizationsSucceeded,
            long authorizationsFailed,
            Double authorizationSuccessRate,
            long capturedCount,
            long capturedAmount,
            long refundedCount,
            long refundedAmount,
            long feeAmount,
            long netAmount) {}

    private final StatsStore stats;
    private final int maxDays;

    public SummaryReport(StatsStore stats, ReportingProperties properties) {
        this.stats = stats;
        this.maxDays = properties.summary().maxDays();
    }

    public Summary summary(Caller caller, Request request) {
        boolean livemode = ReadAccess.livemode(caller, request.livemode());
        String granularity = request.granularity() == null ? "day" : request.granularity();
        if (!granularity.equals("day")) {
            throw invalid("granularity must be day.");
        }
        ZoneId zone = zone(request.timezone());
        LocalDate from = date("from", request.from());
        LocalDate to = date("to", request.to());
        if (to.isBefore(from)) {
            throw invalid("to must not be before from.");
        }
        if (ChronoUnit.DAYS.between(from, to) + 1 > maxDays) {
            throw invalid("A summary covers at most " + maxDays + " days.");
        }
        if (!LocalDays.alignsWithBuckets(from, to, zone)) {
            throw invalid(
                    "In these dates "
                            + zone.getId()
                            + " has a UTC offset that is not a whole number of quarter hours.");
        }

        List<Bucket> buckets =
                stats.buckets(
                        caller.merchantId(),
                        livemode,
                        LocalDays.start(from, zone),
                        LocalDays.start(to.plusDays(1), zone));
        return new Summary(livemode, zone, granularity, from, to, series(buckets, from, to, zone));
    }

    /** Adds buckets up into days; pure, so the day boundaries are unit-tested without a DB. */
    static List<Series> series(List<Bucket> buckets, LocalDate from, LocalDate to, ZoneId zone) {
        Map<String, Map<LocalDate, long[]>> byCurrency = new TreeMap<>();
        for (Bucket b : buckets) {
            LocalDate day = LocalDays.dayOf(b.start(), zone);
            long[] t =
                    byCurrency
                            .computeIfAbsent(b.currency(), c -> new LinkedHashMap<>())
                            .computeIfAbsent(day, d -> new long[9]);
            t[0] += b.created();
            t[1] += b.authorized();
            t[2] += b.declined();
            t[3] += b.failed();
            t[4] += b.captured();
            t[5] += b.capturedAmount();
            t[6] += b.refunded();
            t[7] += b.refundedAmount();
            t[8] += b.feeAmount();
        }
        List<Series> series = new ArrayList<>();
        byCurrency.forEach((currency, days) -> {
            List<Day> list = new ArrayList<>();
            for (LocalDate d : LocalDays.between(from, to)) {
                list.add(day(d, days.getOrDefault(d, new long[9])));
            }
            series.add(new Series(currency, list));
        });
        return series;
    }

    private static Day day(LocalDate date, long[] t) {
        long failed = t[2] + t[3];
        long outcomes = t[1] + failed;
        Double rate =
                outcomes == 0
                        ? null
                        : BigDecimal.valueOf(t[1])
                                .divide(BigDecimal.valueOf(outcomes), 4, RoundingMode.HALF_UP)
                                .doubleValue();
        return new Day(
                date, t[0], t[1], failed, rate, t[4], t[5], t[6], t[7], t[8], t[5] - t[7] - t[8]);
    }

    private static ZoneId zone(String timezone) {
        if (timezone == null) {
            return ZoneId.of("UTC");
        }
        try {
            return ZoneId.of(timezone);
        } catch (DateTimeException e) {
            throw invalid("timezone must be an IANA time zone, e.g. Asia/Kolkata.");
        }
    }

    private static LocalDate date(String name, String value) {
        if (value == null) {
            throw invalid(name + " is required (a date, e.g. 2026-12-01).");
        }
        LocalDate date;
        try {
            date = LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(name + " must be a date, e.g. 2026-12-01.");
        }
        if (date.isBefore(EARLIEST) || date.isAfter(LATEST)) {
            throw invalid(name + " must be between " + EARLIEST + " and " + LATEST + ".");
        }
        return date;
    }

    private static PaystreamException invalid(String message) {
        return new PaystreamException(ErrorCode.VALIDATION_FAILED, message);
    }
}

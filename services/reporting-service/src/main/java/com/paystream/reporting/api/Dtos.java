package com.paystream.reporting.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.query.SummaryReport.Day;
import com.paystream.reporting.query.SummaryReport.Series;
import com.paystream.reporting.query.SummaryReport.Summary;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Wire formats of the read API (snake_case, phase-12 §5.1). */
final class Dtos {

    private Dtos() {}

    /** A page, as the API's other lists: {@code {"object":"list","data":[…],"has_more":…}}. */
    record PageResponse<T>(String object, List<T> data, boolean hasMore) {
        static <T> PageResponse<T> of(List<T> data, boolean hasMore) {
            return new PageResponse<>("list", data, hasMore);
        }
    }

    /**
     * One payment as the list shows it: the read model's view, a moment behind payment-service.
     * {@code fee} and {@code net} are what the ledger booked.
     */
    record PaymentSummary(
            String id,
            String object,
            boolean livemode,
            String status,
            Long amount,
            String currency,
            String captureMethod,
            String paymentMethodType,
            long amountAuthorized,
            long amountCaptured,
            long amountRefunded,
            long fee,
            long net,
            String cardBrand,
            String cardLast4,
            String failureCode,
            Instant createdAt,
            Instant authorizedAt,
            Instant capturedAt) {

        static PaymentSummary of(PaymentRow r) {
            return new PaymentSummary(
                    PublicIds.encode(IdPrefix.PAYMENT, r.paymentId()),
                    "payment",
                    r.livemode(),
                    r.status(),
                    r.amount(),
                    r.currency(),
                    r.captureMethod(),
                    r.paymentMethodType(),
                    r.amountAuthorized(),
                    r.amountCaptured(),
                    r.amountRefunded(),
                    r.feeAmount(),
                    r.netAmount(),
                    r.cardBrand(),
                    r.cardLast4(),
                    r.failureCode(),
                    r.createdAt(),
                    r.authorizedAt(),
                    r.capturedAt());
        }
    }

    record SummaryResponse(
            String object,
            boolean livemode,
            String timezone,
            String granularity,
            LocalDate from,
            LocalDate to,
            List<SeriesResponse> series) {

        static SummaryResponse of(Summary s) {
            return new SummaryResponse(
                    "report.summary",
                    s.livemode(),
                    s.timezone().getId(),
                    s.granularity(),
                    s.from(),
                    s.to(),
                    s.series().stream().map(SeriesResponse::of).toList());
        }
    }

    record SeriesResponse(String currency, List<DayResponse> days) {
        static SeriesResponse of(Series s) {
            return new SeriesResponse(
                    s.currency(), s.days().stream().map(DayResponse::of).toList());
        }
    }

    record DayResponse(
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
            long netAmount) {

        static DayResponse of(Day d) {
            return new DayResponse(
                    d.date(),
                    d.paymentsCreated(),
                    d.authorizationsSucceeded(),
                    d.authorizationsFailed(),
                    d.authorizationSuccessRate(),
                    d.capturedCount(),
                    d.capturedAmount(),
                    d.refundedCount(),
                    d.refundedAmount(),
                    d.feeAmount(),
                    d.netAmount());
        }
    }
}

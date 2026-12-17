package com.paystream.payment.application.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentAuthorizationPendingV1;
import com.paystream.events.payment.PaymentAuthorizedV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCaptureFailedV1;
import com.paystream.events.payment.PaymentCapturePendingV1;
import com.paystream.events.payment.PaymentCaptureUnknownV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentDeclinedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentFailedV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentOutcomeUnknownV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundReason;
import com.paystream.events.refund.RefundSucceededV1;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.Refund;
import java.time.Instant;
import java.util.Locale;

/**
 * Turns a payment into its events (Phase 6 design §2.3). Plain functions: no Spring, no I/O.
 *
 * <p>{@code aggregate_version} is the payment's {@code @Version} <b>after</b> the change, so the
 * caller must flush first. Every event-emitting change bumps that version, which is what makes the
 * per-payment order safe (design §2.5): of two concurrent changes, the loser's {@code UPDATE …
 * WHERE version = ?} matches nothing and its whole transaction, outbox row included, rolls back.
 */
public final class PaymentEvents {

    static final String PRODUCER = "payment-service";

    private PaymentEvents() {}

    public static EventEnvelope created(Payment p, String correlationId) {
        return envelope(
                p,
                new PaymentCreatedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        CaptureMethod.valueOf(p.getCaptureMethod().name()),
                        PaymentMethodType.valueOf(
                                p.getPaymentMethodType().toUpperCase(Locale.ROOT)),
                        p.getExpiresAt(),
                        p.getCreatedAt()),
                p.getCreatedAt(),
                correlationId);
    }

    /**
     * @param previousStatus the status the payment left (r2 {@code previous_status}): read it
     *     before calling {@code cancel}.
     */
    public static EventEnvelope cancelled(
            Payment p,
            com.paystream.payment.domain.PaymentStatus previousStatus,
            String correlationId) {
        return cancelled(p, previousStatus, correlationId, null);
    }

    /**
     * @param causationId the reply that made Paystream cancel (an automatic capture failed)
     */
    public static EventEnvelope cancelled(
            Payment p,
            com.paystream.payment.domain.PaymentStatus previousStatus,
            String correlationId,
            String causationId) {
        return envelope(
                p,
                new PaymentCancelledV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        CancellationReason.valueOf(p.getCancellationReason().name()),
                        p.getCancelledAt(),
                        PaymentStatus.valueOf(previousStatus.name())),
                p.getCancelledAt(),
                correlationId,
                causationId);
    }

    /** No request caused it: {@code correlation_id} is null (the sweeper). */
    public static EventEnvelope expired(
            Payment p, com.paystream.payment.domain.PaymentStatus previousStatus) {
        return envelope(
                p,
                new PaymentExpiredV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.getUpdatedAt(),
                        PaymentStatus.valueOf(previousStatus.name())),
                p.getUpdatedAt(),
                null);
    }

    // --- Phase 7: one event per transition (P7-7). causationId = the reply that caused it --------

    public static EventEnvelope authorizationPending(Payment p, String correlationId) {
        return envelope(
                p,
                new PaymentAuthorizationPendingV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        captureMethod(p),
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId);
    }

    public static EventEnvelope authorized(Payment p, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentAuthorizedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.amountAuthorized().minorUnits(),
                        captureMethod(p),
                        CardBrand.valueOf(p.getCardBrand().toUpperCase(Locale.ROOT)),
                        p.getCardLast4(),
                        p.getAuthorizedAt()),
                p.getAuthorizedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope declined(Payment p, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentDeclinedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.getFailureCode(),
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope failed(Payment p, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentFailedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.getFailureCode(),
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope outcomeUnknown(
            Payment p, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentOutcomeUnknownV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope capturePending(
            Payment p, long captureAmount, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentCapturePendingV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        captureAmount,
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope captured(Payment p, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentCapturedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        p.amountCaptured().minorUnits(),
                        p.getCapturedAt()),
                p.getCapturedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope captureUnknown(
            Payment p, long captureAmount, String correlationId, String causationId) {
        return envelope(
                p,
                new PaymentCaptureUnknownV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        captureAmount,
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    public static EventEnvelope captureFailed(
            Payment p,
            long captureAmount,
            String failureCode,
            String correlationId,
            String causationId) {
        return envelope(
                p,
                new PaymentCaptureFailedV1(
                        p.publicId(),
                        status(p),
                        p.amount().minorUnits(),
                        p.getCurrency().name(),
                        captureAmount,
                        failureCode,
                        p.getUpdatedAt()),
                p.getUpdatedAt(),
                correlationId,
                causationId);
    }

    private static CaptureMethod captureMethod(Payment p) {
        return CaptureMethod.valueOf(p.getCaptureMethod().name());
    }

    private static PaymentStatus status(Payment p) {
        return PaymentStatus.valueOf(p.getStatus().name());
    }

    // --- Phase 9: refunds. Aggregate = the payment (§5.2): its version after the reservation ---

    public static EventEnvelope refundCreated(Payment p, Refund r, String correlationId) {
        return envelope(
                p,
                new RefundCreatedV1(
                        r.publicId(),
                        p.publicId(),
                        r.amount().minorUnits(),
                        r.getCurrency().name(),
                        r.getCreatedAt(),
                        r.getReason() == null ? null : RefundReason.valueOf(r.getReason().name())),
                r.getCreatedAt(),
                correlationId);
    }

    /** The bank refunded: {@code p} is PARTIALLY_REFUNDED or REFUNDED now (design §5.2). */
    public static EventEnvelope refundSucceeded(
            Payment p, Refund r, String acquirerRequestId, String correlationId, String causation) {
        return envelope(
                p,
                new RefundSucceededV1(
                        r.publicId(),
                        p.publicId(),
                        r.amount().minorUnits(),
                        r.getCurrency().name(),
                        acquirerRequestId,
                        status(p),
                        p.amountRefunded().minorUnits(),
                        r.getCompletedAt()),
                r.getCompletedAt(),
                correlationId,
                causation);
    }

    /** The refund did not happen; its amount is refundable again. */
    public static EventEnvelope refundFailed(
            Payment p, Refund r, String correlationId, String causation) {
        return envelope(
                p,
                new RefundFailedV1(
                        r.publicId(),
                        p.publicId(),
                        r.amount().minorUnits(),
                        r.getCurrency().name(),
                        r.getFailureCode(),
                        r.getCompletedAt()),
                r.getCompletedAt(),
                correlationId,
                causation);
    }

    private static EventEnvelope envelope(
            Payment p, EventPayload data, Instant occurredAt, String correlationId) {
        return envelope(p, data, occurredAt, correlationId, null);
    }

    private static EventEnvelope envelope(
            Payment p,
            EventPayload data,
            Instant occurredAt,
            String correlationId,
            String causationId) {
        return EventEnvelope.builder(data)
                .aggregateVersion(p.getVersion())
                .merchantId(PublicIds.encode(IdPrefix.MERCHANT, p.getMerchantId()))
                .livemode(p.isLivemode())
                .occurredAt(occurredAt)
                .producer(PRODUCER)
                .correlationId(correlationId)
                .causationId(causationId)
                .build();
    }
}

package com.paystream.payment.application.events;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.payment.domain.Payment;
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
                correlationId);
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

    private static PaymentStatus status(Payment p) {
        return PaymentStatus.valueOf(p.getStatus().name());
    }

    private static EventEnvelope envelope(
            Payment p, EventPayload data, Instant occurredAt, String correlationId) {
        return EventEnvelope.builder(data)
                .aggregateVersion(p.getVersion())
                .merchantId(PublicIds.encode(IdPrefix.MERCHANT, p.getMerchantId()))
                .livemode(p.isLivemode())
                .occurredAt(occurredAt)
                .producer(PRODUCER)
                .correlationId(correlationId)
                .build();
    }
}

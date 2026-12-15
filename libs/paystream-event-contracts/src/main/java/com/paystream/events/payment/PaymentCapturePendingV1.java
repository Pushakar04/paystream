package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.capture_pending} v1. Capture has been requested.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.capture_pending/v1/}.
 */
public record PaymentCapturePendingV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) long captureAmount,
        @JsonProperty(required = true) Instant captureRequestedAt)
        implements EventPayload {

    public PaymentCapturePendingV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.positiveAmount(captureAmount, "capture_amount");
        captureRequestedAt = Fields.millis(captureRequestedAt, "capture_requested_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_CAPTURE_PENDING_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

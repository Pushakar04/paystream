package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.authorization_pending} v1. The merchant confirmed the payment; authorization has
 * been requested.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.authorization_pending/v1/}.
 */
public record PaymentAuthorizationPendingV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) CaptureMethod captureMethod,
        @JsonProperty(required = true) Instant confirmedAt)
        implements EventPayload {

    public PaymentAuthorizationPendingV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.required(captureMethod, "capture_method");
        confirmedAt = Fields.millis(confirmedAt, "confirmed_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_AUTHORIZATION_PENDING_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

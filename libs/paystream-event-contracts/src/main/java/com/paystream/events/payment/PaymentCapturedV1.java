package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.captured} v1. The acquirer captured the amount.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.captured/v1/}.
 */
public record PaymentCapturedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) long amountCaptured,
        @JsonProperty(required = true) Instant capturedAt)
        implements EventPayload {

    public PaymentCapturedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.positiveAmount(amountCaptured, "amount_captured");
        capturedAt = Fields.millis(capturedAt, "captured_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_CAPTURED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

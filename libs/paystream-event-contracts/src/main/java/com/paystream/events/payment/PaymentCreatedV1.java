package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.created} v1: a payment was created through {@code POST /v1/payments}.
 *
 * <p>No description, metadata, merchant or customer references, and no payment-method token: free
 * text and personal data stay out of events (decision P5-6). Card brand and last 4 digits are not
 * known until authorization; they will arrive as optional fields with the phase that produces them.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.created/v1/}.
 */
public record PaymentCreatedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) CaptureMethod captureMethod,
        @JsonProperty(required = true) PaymentMethodType paymentMethodType,
        @JsonProperty(required = true) Instant expiresAt,
        @JsonProperty(required = true) Instant createdAt)
        implements EventPayload {

    public PaymentCreatedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.required(captureMethod, "capture_method");
        Fields.required(paymentMethodType, "payment_method_type");
        expiresAt = Fields.millis(expiresAt, "expires_at");
        createdAt = Fields.millis(createdAt, "created_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_CREATED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

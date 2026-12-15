package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.declined} v1. The authorization was declined (final).
 *
 * <p>Schema: {@code paystream-events/schemas/payment.declined/v1/}.
 */
public record PaymentDeclinedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String declineCode,
        @JsonProperty(required = true) Instant declinedAt)
        implements EventPayload {

    public PaymentDeclinedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.code(declineCode, "decline_code");
        declinedAt = Fields.millis(declinedAt, "declined_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_DECLINED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

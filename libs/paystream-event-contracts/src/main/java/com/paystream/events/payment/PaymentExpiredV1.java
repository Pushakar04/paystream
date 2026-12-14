package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.expired} v1: the expiry sweeper expired a payment nobody confirmed in time. No
 * request caused it, so its envelope has {@code correlation_id: null}.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.expired/v1/}.
 */
public record PaymentExpiredV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) Instant expiredAt)
        implements EventPayload {

    public PaymentExpiredV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        expiredAt = Fields.millis(expiredAt, "expired_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_EXPIRED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

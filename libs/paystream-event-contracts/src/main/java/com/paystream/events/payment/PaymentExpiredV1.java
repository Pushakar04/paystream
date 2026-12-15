package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.expired} v1: the expiry sweeper expired a payment that waited too long: not
 * confirmed in time ({@code CREATED}), or, from Phase 7, authorized but never captured ({@code
 * AUTHORIZED}, P7-11). No request caused it, so its envelope has {@code correlation_id: null}.
 *
 * <p>{@code previous_status} (revision r2, Phase 7) is the status the payment left: {@code CREATED}
 * or {@code AUTHORIZED}. When it is {@code AUTHORIZED} there was a hold, and a void follows. It is
 * optional: messages from a producer older than r2 don't have it, and then it is {@code null} here.
 * A {@code null} is left out of the JSON, never written as {@code null}.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.expired/v1/}.
 */
public record PaymentExpiredV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) Instant expiredAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) PaymentStatus previousStatus)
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

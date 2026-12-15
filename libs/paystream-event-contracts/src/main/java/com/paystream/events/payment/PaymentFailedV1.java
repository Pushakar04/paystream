package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.failed} v1. The authorization could not be performed, e.g. the acquirer was
 * unreachable (final).
 *
 * <p>Schema: {@code paystream-events/schemas/payment.failed/v1/}.
 */
public record PaymentFailedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String failureCode,
        @JsonProperty(required = true) Instant failedAt)
        implements EventPayload {

    public PaymentFailedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.code(failureCode, "failure_code");
        failedAt = Fields.millis(failedAt, "failed_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_FAILED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

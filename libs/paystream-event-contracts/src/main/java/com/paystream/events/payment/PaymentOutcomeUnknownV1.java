package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.outcome_unknown} v1. The authorization outcome is unknown; status inquiries are
 * resolving it.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.outcome_unknown/v1/}.
 */
public record PaymentOutcomeUnknownV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) Instant outcomeUnknownAt)
        implements EventPayload {

    public PaymentOutcomeUnknownV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        outcomeUnknownAt = Fields.millis(outcomeUnknownAt, "outcome_unknown_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_OUTCOME_UNKNOWN_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

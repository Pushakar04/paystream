package com.paystream.events.refund;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code refund.created} v1: a merchant asked to refund part or all of a captured payment, and the
 * amount is now reserved on the payment (Phase 9 design §2.2). The money has not moved yet: that is
 * {@code refund.succeeded}.
 *
 * <p>The aggregate is the <b>payment</b> (the envelope's aggregate types are closed, and the refund
 * changes the payment row: its reservation). So the event is keyed and ordered by the payment, and
 * {@code aggregate_version} is the payment's version after the reservation.
 *
 * <p>{@code reason} is optional: the merchant may give none. No metadata (free text stays out of
 * events, P5-6).
 *
 * <p>Schema: {@code paystream-events/schemas/refund.created/v1/}.
 */
public record RefundCreatedV1(
        @JsonProperty(required = true) String refundId,
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) Instant createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) RefundReason reason)
        implements EventPayload {

    public RefundCreatedV1 {
        Fields.publicId(IdPrefix.REFUND, refundId, "refund_id");
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        createdAt = Fields.millis(createdAt, "created_at");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_CREATED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

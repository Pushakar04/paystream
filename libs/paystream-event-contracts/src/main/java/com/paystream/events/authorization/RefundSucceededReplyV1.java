package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.refund_succeeded} v1. Reply: the acquirer refunded the amount. (Named
 * "Reply" in Java only, to tell it apart from the payment event {@code refund.succeeded}.)
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.refund_succeeded/v1/}.
 */
public record RefundSucceededReplyV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) long amountRefunded,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String acquirerReference,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public RefundSucceededReplyV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amountRefunded, "amount_refunded");
        Fields.currency(currency, "currency");
        Fields.acquirerReference(acquirerReference, "acquirer_reference");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.REFUND, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_SUCCEEDED_REPLY_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

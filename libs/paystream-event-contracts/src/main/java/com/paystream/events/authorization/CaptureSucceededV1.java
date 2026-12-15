package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.capture_succeeded} v1. Reply: the acquirer captured the amount.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.capture_succeeded/v1/}.
 */
public record CaptureSucceededV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) long amountCaptured,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String acquirerReference,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public CaptureSucceededV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amountCaptured, "amount_captured");
        Fields.currency(currency, "currency");
        Fields.acquirerReference(acquirerReference, "acquirer_reference");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.CAPTURE, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.CAPTURE_SUCCEEDED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.void_succeeded} v1. Reply: the authorization was released.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.void_succeeded/v1/}.
 */
public record VoidSucceededV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public VoidSucceededV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.VOID, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.VOID_SUCCEEDED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

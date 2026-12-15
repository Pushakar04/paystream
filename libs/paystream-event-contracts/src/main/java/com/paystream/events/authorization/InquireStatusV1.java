package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.inquire_status} v1. Command: ask the acquirer what happened to an operation
 * whose outcome is unknown. Never re-sends it.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.inquire_status/v1/}.
 */
public record InquireStatusV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) AcquirerOperation operation,
        @JsonProperty(required = true) String acquirerRequestId)
        implements EventPayload {

    public InquireStatusV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(operation, "operation");
        AcquirerRequestIds.check(paymentId, acquirerRequestId, operation, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.INQUIRE_STATUS_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

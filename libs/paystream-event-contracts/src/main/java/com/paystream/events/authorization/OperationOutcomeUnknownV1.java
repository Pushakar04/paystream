package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.operation_outcome_unknown} v1. Reply: the request was sent but the outcome
 * is unknown; an inquiry will follow (§2.5).
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.operation_outcome_unknown/v1/}.
 */
public record OperationOutcomeUnknownV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) AcquirerOperation operation,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) UnknownOutcomeReason reason)
        implements EventPayload {

    public OperationOutcomeUnknownV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(operation, "operation");
        Fields.required(reason, "reason");
        AcquirerRequestIds.check(paymentId, acquirerRequestId, operation, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.OPERATION_OUTCOME_UNKNOWN_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

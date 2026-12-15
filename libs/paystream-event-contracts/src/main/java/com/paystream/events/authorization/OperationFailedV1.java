package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.operation_failed} v1. Reply: the operation definitely did not happen at the
 * acquirer (§2.5).
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.operation_failed/v1/}.
 */
public record OperationFailedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) AcquirerOperation operation,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) OperationFailureCode failureCode)
        implements EventPayload {

    public OperationFailedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(operation, "operation");
        Fields.required(failureCode, "failure_code");
        AcquirerRequestIds.check(paymentId, acquirerRequestId, operation, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.OPERATION_FAILED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

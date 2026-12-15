package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.capture_failed} v1. Reply: the acquirer refused the capture.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.capture_failed/v1/}.
 */
public record CaptureFailedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String failureCode,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public CaptureFailedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.code(failureCode, "failure_code");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.CAPTURE, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.CAPTURE_FAILED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

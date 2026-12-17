package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.refund_failed} v1. Reply: the acquirer processed the refund and refused it
 * ({@code refund_exceeds_captured}, {@code refund_not_allowed}, ...). The bank's word, like {@code
 * capture_failed}; a refund that never reached the bank is {@code operation_failed} instead.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.refund_failed/v1/}.
 */
public record RefundFailedReplyV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String failureCode,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public RefundFailedReplyV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.code(failureCode, "failure_code");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.REFUND, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_FAILED_REPLY_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.refund_payment} v1. Command: give back {@code amount} of a capture (Phase 9
 * design §2.5).
 *
 * <p>{@code acquirer_request_id} is {@code <payment_id>:refund:<n>}, n = the refund's number in its
 * payment (P9-4): the bank's idempotency key, the same for a resend and every inquiry. No refund
 * id: the request id already names the refund, and replies correlate by it, like every other
 * operation.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.refund_payment/v1/}.
 */
public record RefundPaymentV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String captureRequestId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency)
        implements EventPayload {

    public RefundPaymentV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.REFUND, "acquirer_request_id");
        AcquirerRequestIds.check(
                paymentId, captureRequestId, AcquirerOperation.CAPTURE, "capture_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_PAYMENT_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

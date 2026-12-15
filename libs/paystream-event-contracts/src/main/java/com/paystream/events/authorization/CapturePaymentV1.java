package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.capture_payment} v1. Command: capture (part of) an approved authorization.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.capture_payment/v1/}.
 */
public record CapturePaymentV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String authorizationRequestId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency)
        implements EventPayload {

    public CapturePaymentV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.CAPTURE, "acquirer_request_id");
        AcquirerRequestIds.check(
                paymentId,
                authorizationRequestId,
                AcquirerOperation.AUTHORIZE,
                "authorization_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.CAPTURE_PAYMENT_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

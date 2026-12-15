package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.void_authorization} v1. Command: release an approved authorization
 * (compensation, §2.6).
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.void_authorization/v1/}.
 */
public record VoidAuthorizationV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String authorizationRequestId)
        implements EventPayload {

    public VoidAuthorizationV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.VOID, "acquirer_request_id");
        AcquirerRequestIds.check(
                paymentId,
                authorizationRequestId,
                AcquirerOperation.AUTHORIZE,
                "authorization_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.VOID_AUTHORIZATION_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

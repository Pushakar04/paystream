package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.declined} v1. Reply: the issuer or acquirer declined the authorization.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.declined/v1/}.
 */
public record AuthorizationDeclinedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) String declineCode,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public AuthorizationDeclinedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.code(declineCode, "decline_code");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.AUTHORIZE, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.AUTHORIZATION_DECLINED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

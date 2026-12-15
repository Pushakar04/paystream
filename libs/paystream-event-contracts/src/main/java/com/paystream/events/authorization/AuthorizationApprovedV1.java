package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.approved} v1. Reply: the acquirer approved the authorization.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.approved/v1/}.
 */
public record AuthorizationApprovedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) long amountAuthorized,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String authorizationCode,
        @JsonProperty(required = true) String acquirerReference,
        @JsonProperty(required = true) Card card,
        @JsonProperty(required = true) Via via)
        implements EventPayload {

    public AuthorizationApprovedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amountAuthorized, "amount_authorized");
        Fields.currency(currency, "currency");
        Fields.authorizationCode(authorizationCode, "authorization_code");
        Fields.acquirerReference(acquirerReference, "acquirer_reference");
        Fields.required(card, "card");
        Fields.required(via, "via");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.AUTHORIZE, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.AUTHORIZATION_APPROVED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

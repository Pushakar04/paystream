package com.paystream.events.authorization;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;

/**
 * {@code authorization.authorize_payment} v1. Command: authorize the payment at the acquirer.
 * merchant_id and livemode are in the envelope.
 *
 * <p>Schema: {@code paystream-events/schemas/authorization.authorize_payment/v1/}.
 */
public record AuthorizePaymentV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) PaymentMethod paymentMethod)
        implements EventPayload {

    public AuthorizePaymentV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.required(paymentMethod, "payment_method");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.AUTHORIZE, "acquirer_request_id");
    }

    @Override
    public EventType eventType() {
        return EventType.AUTHORIZE_PAYMENT_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

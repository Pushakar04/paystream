package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.authorized} v1. The acquirer approved the authorization: the funds are on hold.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.authorized/v1/}.
 */
public record PaymentAuthorizedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) long amountAuthorized,
        @JsonProperty(required = true) CaptureMethod captureMethod,
        @JsonProperty(required = true) CardBrand cardBrand,
        @JsonProperty(required = true) String cardLast4,
        @JsonProperty(required = true) Instant authorizedAt)
        implements EventPayload {

    public PaymentAuthorizedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.positiveAmount(amountAuthorized, "amount_authorized");
        Fields.required(captureMethod, "capture_method");
        Fields.required(cardBrand, "card_brand");
        Fields.last4(cardLast4, "card_last4");
        authorizedAt = Fields.millis(authorizedAt, "authorized_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_AUTHORIZED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

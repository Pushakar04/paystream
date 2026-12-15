package com.paystream.events.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code payment.capture_failed} v1. A manual capture was refused; the payment is AUTHORIZED again
 * (P7-7). An automatic capture that fails emits payment.cancelled instead.
 *
 * <p>Schema: {@code paystream-events/schemas/payment.capture_failed/v1/}.
 */
public record PaymentCaptureFailedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) PaymentStatus status,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) long captureAmount,
        @JsonProperty(required = true) String failureCode,
        @JsonProperty(required = true) Instant captureFailedAt)
        implements EventPayload {

    public PaymentCaptureFailedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(status, "status");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.positiveAmount(captureAmount, "capture_amount");
        Fields.code(failureCode, "failure_code");
        captureFailedAt = Fields.millis(captureFailedAt, "capture_failed_at");
    }

    @Override
    public EventType eventType() {
        return EventType.PAYMENT_CAPTURE_FAILED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

package com.paystream.events.refund;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;

/**
 * {@code refund.failed} v1: the refund definitely did not happen, and its amount is refundable
 * again (Phase 9 design §2.2). {@code failure_code} is the bank's refusal ({@code
 * refund_not_allowed}) or Paystream's own ({@code acquirer_not_processed}, {@code
 * acquirer_unreachable}). The merchant creates a new refund to try again (P9-4).
 *
 * <p>Schema: {@code paystream-events/schemas/refund.failed/v1/}.
 */
public record RefundFailedV1(
        @JsonProperty(required = true) String refundId,
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String failureCode,
        @JsonProperty(required = true) Instant failedAt)
        implements EventPayload {

    public RefundFailedV1 {
        Fields.publicId(IdPrefix.REFUND, refundId, "refund_id");
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        Fields.code(failureCode, "failure_code");
        failedAt = Fields.millis(failedAt, "failed_at");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_FAILED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

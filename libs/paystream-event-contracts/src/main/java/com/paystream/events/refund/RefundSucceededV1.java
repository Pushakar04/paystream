package com.paystream.events.refund;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.payment.PaymentStatus;
import java.time.Instant;

/**
 * {@code refund.succeeded} v1: the bank gave {@code amount} back to the payer (Phase 9 design
 * §2.2). The ledger books it (Dr merchant payable, Cr acquirer receivable, P9-6); reconciliation
 * matches it with the bank's file by {@code acquirer_request_id}.
 *
 * <p>Aggregate: the payment, whose refunded total and status this changed ({@code amount_refunded},
 * {@code payment_status}: {@code PARTIALLY_REFUNDED} or {@code REFUNDED}).
 *
 * <p>Schema: {@code paystream-events/schemas/refund.succeeded/v1/}.
 */
public record RefundSucceededV1(
        @JsonProperty(required = true) String refundId,
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) PaymentStatus paymentStatus,
        @JsonProperty(required = true) long amountRefunded,
        @JsonProperty(required = true) Instant succeededAt)
        implements EventPayload {

    public RefundSucceededV1 {
        Fields.publicId(IdPrefix.REFUND, refundId, "refund_id");
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.positiveAmount(amount, "amount");
        Fields.currency(currency, "currency");
        AcquirerRequestIds.check(
                paymentId, acquirerRequestId, AcquirerOperation.REFUND, "acquirer_request_id");
        Fields.required(paymentStatus, "payment_status");
        Fields.positiveAmount(amountRefunded, "amount_refunded");
        if (amountRefunded < amount) {
            throw new IllegalArgumentException(
                    "amount_refunded (the payment's total) can't be less than this refund");
        }
        succeededAt = Fields.millis(succeededAt, "succeeded_at");
    }

    @Override
    public EventType eventType() {
        return EventType.REFUND_SUCCEEDED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

package com.paystream.events.reconciliation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * {@code reconciliation.discrepancy_detected} v1: a run found the bank, Paystream and the books
 * disagreeing about one operation (Phase 9 design §2.9). Announced once, when the discrepancy is
 * first seen; later runs that still see it don't announce it again. Reconciliation never changes
 * money itself: this is information for people and later consumers (Phase 10 notifications, Phase
 * 12 reporting).
 *
 * <p>Aggregate {@code payment}, keyed by payment. Reconciliation doesn't change the payment, so the
 * envelope's {@code aggregate_version} is 0: it orders nothing (as built, phase-09 §14.2).
 *
 * @param acquirerRequestId the operation at the bank, when the discrepancy is about one
 * @param refundId the refund, when it is about one
 * @param businessDate the file's day ({@code YYYY-MM-DD}, UTC)
 * @param bankAmount what the bank's file says, when it lists the operation with an amount
 * @param ourAmount what Paystream says, when it has the operation with an amount
 */
public record DiscrepancyDetectedV1(
        @JsonProperty(required = true) DiscrepancyKind kind,
        @JsonProperty(required = true) String paymentId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String acquirerRequestId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String refundId,
        @JsonProperty(required = true) String businessDate,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long bankAmount,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long ourAmount,
        @JsonProperty(required = true) Instant detectedAt)
        implements EventPayload {

    public DiscrepancyDetectedV1 {
        Fields.required(kind, "kind");
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        if (acquirerRequestId != null) {
            AcquirerRequestIds.check(
                    paymentId, acquirerRequestId, AcquirerOperation.UNKNOWN, "acquirer_request_id");
        }
        Fields.nullablePublicId(IdPrefix.REFUND, refundId, "refund_id");
        Fields.required(businessDate, "business_date");
        try {
            if (!LocalDate.parse(businessDate).toString().equals(businessDate)) {
                throw new IllegalArgumentException("business_date must be YYYY-MM-DD");
            }
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("business_date must be YYYY-MM-DD", e);
        }
        if (bankAmount != null) {
            Fields.positiveAmount(bankAmount, "bank_amount");
        }
        if (ourAmount != null) {
            Fields.positiveAmount(ourAmount, "our_amount");
        }
        detectedAt = Fields.millis(detectedAt, "detected_at");
    }

    @Override
    public EventType eventType() {
        return EventType.DISCREPANCY_DETECTED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

package com.paystream.events.reconciliation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.Card;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * {@code reconciliation.outcome_resolved} v1: the bank's activity files give the final outcome of
 * an operation Paystream still has as unknown, or one it got wrong (Phase 9 design §2.9, §2.11).
 * payment-service applies it like an inquiry's answer, if its saga or refund still waits for that
 * operation; otherwise it is stale and ignored.
 *
 * <p>The details of a success are what the reply would have carried, taken from the file: an
 * authorization's code, reference and card, a capture's or refund's reference and amount. They are
 * required for a success of an operation that has them, and absent otherwise.
 *
 * <p>{@code aggregate_version} is 0, as for every reconciliation event (phase-09 §14.2 item 10).
 */
public record OutcomeResolvedV1(
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) AcquirerOperation operation,
        @JsonProperty(required = true) String acquirerRequestId,
        @JsonProperty(required = true) ResolvedOutcome outcome,
        @JsonProperty(required = true) String businessDate,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long amount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String currency,
        @JsonInclude(JsonInclude.Include.NON_NULL) String acquirerReference,
        @JsonInclude(JsonInclude.Include.NON_NULL) String authorizationCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Card card,
        @JsonInclude(JsonInclude.Include.NON_NULL) String declineCode,
        @JsonProperty(required = true) Instant resolvedAt)
        implements EventPayload {

    public OutcomeResolvedV1 {
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.required(operation, "operation");
        AcquirerRequestIds.check(paymentId, acquirerRequestId, operation, "acquirer_request_id");
        Fields.required(outcome, "outcome");
        Fields.required(businessDate, "business_date");
        try {
            if (!LocalDate.parse(businessDate).toString().equals(businessDate)) {
                throw new IllegalArgumentException("business_date must be YYYY-MM-DD");
            }
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("business_date must be YYYY-MM-DD", e);
        }
        if (amount != null) {
            Fields.positiveAmount(amount, "amount");
        }
        if (currency != null) {
            Fields.currency(currency, "currency");
        }
        if (acquirerReference != null) {
            Fields.acquirerReference(acquirerReference, "acquirer_reference");
        }
        if (authorizationCode != null) {
            Fields.authorizationCode(authorizationCode, "authorization_code");
        }
        if (declineCode != null) {
            Fields.code(declineCode, "decline_code");
        }
        if (outcome == ResolvedOutcome.SUCCEEDED) {
            boolean moves =
                    operation == AcquirerOperation.AUTHORIZE
                            || operation == AcquirerOperation.CAPTURE
                            || operation == AcquirerOperation.REFUND;
            if (moves && (amount == null || currency == null || acquirerReference == null)) {
                throw new IllegalArgumentException(
                        "a succeeded "
                                + operation.wireName()
                                + " needs amount, currency and"
                                + " acquirer_reference");
            }
            if (operation == AcquirerOperation.AUTHORIZE
                    && (authorizationCode == null || card == null)) {
                throw new IllegalArgumentException(
                        "a succeeded authorize needs authorization_code and card");
            }
        }
        resolvedAt = Fields.millis(resolvedAt, "resolved_at");
    }

    @Override
    public EventType eventType() {
        return EventType.OUTCOME_RESOLVED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}

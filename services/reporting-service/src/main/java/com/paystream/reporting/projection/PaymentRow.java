package com.paystream.reporting.projection;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code payment_read_model}: what the history list shows about a payment (phase-12
 * §2.3, §4). Built only by {@link Projector#apply}; every field is a function of the events
 * applied, never of the clock or of their order.
 *
 * @param status {@code null} while only a ledger event has arrived (a stub)
 * @param statusVersion the {@code aggregate_version} of the event that set {@code status}
 * @param failureVersion the {@code aggregate_version} of the event that set {@code failureCode}
 * @param netAmount captured net minus refunded, as the ledger booked it; may go below zero (the fee
 *     is not returned on a refund, Phase 9)
 * @param lastEventAt the latest {@code occurred_at} applied (business time)
 */
public record PaymentRow(
        UUID paymentId,
        UUID merchantId,
        boolean livemode,
        String status,
        Long statusVersion,
        Long amount,
        String currency,
        String captureMethod,
        String paymentMethodType,
        long amountAuthorized,
        long amountCaptured,
        long amountRefunded,
        long feeAmount,
        long netAmount,
        String cardBrand,
        String cardLast4,
        String failureCode,
        Long failureVersion,
        Instant createdAt,
        Instant authorizedAt,
        Instant capturedAt,
        Instant lastEventAt) {

    /** The row before any event: what the first event of a payment starts from. */
    static PaymentRow empty(UUID paymentId, UUID merchantId, boolean livemode, Instant at) {
        return new PaymentRow(
                paymentId,
                merchantId,
                livemode,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                0,
                0,
                0,
                0,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                at);
    }

    Builder toBuilder() {
        return new Builder(this);
    }

    /** A copy to change field by field; {@link #build()} makes the next immutable row. */
    static final class Builder {
        UUID paymentId;
        UUID merchantId;
        boolean livemode;
        String status;
        Long statusVersion;
        Long amount;
        String currency;
        String captureMethod;
        String paymentMethodType;
        long amountAuthorized;
        long amountCaptured;
        long amountRefunded;
        long feeAmount;
        long netAmount;
        String cardBrand;
        String cardLast4;
        String failureCode;
        Long failureVersion;
        Instant createdAt;
        Instant authorizedAt;
        Instant capturedAt;
        Instant lastEventAt;

        private Builder(PaymentRow r) {
            paymentId = r.paymentId;
            merchantId = r.merchantId;
            livemode = r.livemode;
            status = r.status;
            statusVersion = r.statusVersion;
            amount = r.amount;
            currency = r.currency;
            captureMethod = r.captureMethod;
            paymentMethodType = r.paymentMethodType;
            amountAuthorized = r.amountAuthorized;
            amountCaptured = r.amountCaptured;
            amountRefunded = r.amountRefunded;
            feeAmount = r.feeAmount;
            netAmount = r.netAmount;
            cardBrand = r.cardBrand;
            cardLast4 = r.cardLast4;
            failureCode = r.failureCode;
            failureVersion = r.failureVersion;
            createdAt = r.createdAt;
            authorizedAt = r.authorizedAt;
            capturedAt = r.capturedAt;
            lastEventAt = r.lastEventAt;
        }

        PaymentRow build() {
            return new PaymentRow(
                    paymentId,
                    merchantId,
                    livemode,
                    status,
                    statusVersion,
                    amount,
                    currency,
                    captureMethod,
                    paymentMethodType,
                    amountAuthorized,
                    amountCaptured,
                    amountRefunded,
                    feeAmount,
                    netAmount,
                    cardBrand,
                    cardLast4,
                    failureCode,
                    failureVersion,
                    createdAt,
                    authorizedAt,
                    capturedAt,
                    lastEventAt);
        }
    }
}

package com.paystream.recon.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizationApprovedV1;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.ledger.LedgerLine;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundSucceededV1;
import java.time.Instant;
import java.util.List;

/**
 * One payment's events, as authorization-, payment- and ledger-service write them. Tests play those
 * services: each scenario uses its own merchant and payment.
 */
public final class TestEvents {

    public final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    public final String payment = PublicIds.newId(IdPrefix.PAYMENT);

    public String request(String operation, int n) {
        return payment + ":" + operation + ":" + n;
    }

    public EventEnvelope approved(long amount, Instant at) {
        return envelope(
                new AuthorizationApprovedV1(
                        payment,
                        request("authorize", 1),
                        amount,
                        "INR",
                        "A1B2C3",
                        "acq_auth",
                        new Card(CardBrand.VISA, "4242"),
                        Via.REQUEST),
                "authorization-service",
                at);
    }

    public EventEnvelope declined(Instant at) {
        return envelope(
                new AuthorizationDeclinedV1(
                        payment, request("authorize", 1), "insufficient_funds", Via.REQUEST),
                "authorization-service",
                at);
    }

    public EventEnvelope captureSucceeded(long amount, Instant at) {
        return envelope(
                new CaptureSucceededV1(
                        payment, request("capture", 1), amount, "INR", "acq_cap", Via.REQUEST),
                "authorization-service",
                at);
    }

    public EventEnvelope refundReply(int n, long amount, Instant at) {
        return envelope(
                new RefundSucceededReplyV1(
                        payment, request("refund", n), amount, "INR", "acq_ref", Via.REQUEST),
                "authorization-service",
                at);
    }

    public EventEnvelope unknown(AcquirerOperation operation, int n, Instant at) {
        return envelope(
                new OperationOutcomeUnknownV1(
                        payment,
                        operation,
                        request(operation.wireName(), n),
                        UnknownOutcomeReason.TIMEOUT),
                "authorization-service",
                at);
    }

    /** payment-service: the capture's money moved. */
    public EventEnvelope captured(long amount, Instant at) {
        return envelope(
                new PaymentCapturedV1(payment, PaymentStatus.CAPTURED, amount, "INR", amount, at),
                "payment-service",
                at);
    }

    /** payment-service: a refund's money moved. */
    public EventEnvelope refundSucceeded(String refund, int n, long amount, Instant at) {
        return envelope(
                new RefundSucceededV1(
                        refund,
                        payment,
                        amount,
                        "INR",
                        request("refund", n),
                        PaymentStatus.PARTIALLY_REFUNDED,
                        amount,
                        at),
                "payment-service",
                at);
    }

    /** ledger-service: the capture is in the books (no fee, to keep the lines short). */
    public EventEnvelope capturePosted(long amount, Instant at) {
        return envelope(
                new LedgerEntryPostedV1(
                        PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                        LedgerEntryType.PAYMENT_CAPTURE,
                        payment,
                        "INR",
                        amount,
                        0,
                        amount,
                        lines("acquirer_receivable:INR:test", payable(), amount),
                        at),
                "ledger-service",
                at);
    }

    public EventEnvelope refundPosted(String refund, long amount, Instant at) {
        return envelope(
                new LedgerEntryPostedV1(
                        PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                        LedgerEntryType.PAYMENT_REFUND,
                        payment,
                        "INR",
                        amount,
                        0,
                        amount,
                        lines(payable(), "acquirer_receivable:INR:test", amount),
                        at,
                        refund),
                "ledger-service",
                at);
    }

    private String payable() {
        return "merchant_payable:" + merchant + ":INR:test";
    }

    private static List<LedgerLine> lines(String debit, String credit, long amount) {
        return List.of(
                new LedgerLine(debit, LedgerDirection.DEBIT, amount),
                new LedgerLine(credit, LedgerDirection.CREDIT, amount));
    }

    private EventEnvelope envelope(EventPayload data, String producer, Instant at) {
        return EventEnvelope.builder(data)
                .aggregateVersion(1)
                .merchantId(merchant)
                .livemode(false)
                .occurredAt(at)
                .producer(producer)
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .build();
    }
}

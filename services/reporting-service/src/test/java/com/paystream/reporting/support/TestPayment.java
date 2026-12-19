package com.paystream.reporting.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventPayload;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.ledger.LedgerLine;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentAuthorizationPendingV1;
import com.paystream.events.payment.PaymentAuthorizedV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCaptureFailedV1;
import com.paystream.events.payment.PaymentCapturePendingV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentDeclinedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentFailedV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.events.payment.PaymentOutcomeUnknownV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundSucceededV1;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One payment's events as payment-service and ledger-service write them: every payment and refund
 * event carries the payment's next version, a ledger event the version of the payment event it
 * booked (phase-08 §13.2, phase-09 §5.2). Each call moves the business clock on by one second, so
 * the events of a scenario have distinct, increasing times. Not thread-safe; one per scenario.
 */
public final class TestPayment {

    public final String merchant;
    public final String payment = PublicIds.newId(IdPrefix.PAYMENT);
    public final String currency;
    public final boolean livemode;

    private final long amount;
    private Instant clock;
    private long version = -1;
    private long captured;
    private long refunded;
    private long lastPaymentEventVersion;

    public TestPayment(long amount, Instant start) {
        this(PublicIds.newId(IdPrefix.MERCHANT), amount, "INR", false, start);
    }

    public TestPayment(
            String merchant, long amount, String currency, boolean livemode, Instant start) {
        this.merchant = merchant;
        this.amount = amount;
        this.currency = currency;
        this.livemode = livemode;
        this.clock = start;
    }

    public long amount() {
        return amount;
    }

    public EventEnvelope created(CaptureMethod method) {
        Instant at = tick();
        return payment(
                new PaymentCreatedV1(
                        payment,
                        PaymentStatus.CREATED,
                        amount,
                        currency,
                        method,
                        PaymentMethodType.CARD,
                        at.plus(Duration.ofMinutes(30)),
                        at),
                at);
    }

    public EventEnvelope authorizationPending(CaptureMethod method) {
        Instant at = tick();
        return payment(
                new PaymentAuthorizationPendingV1(
                        payment, PaymentStatus.AUTHORIZATION_PENDING, amount, currency, method, at),
                at);
    }

    public EventEnvelope authorized(CaptureMethod method) {
        Instant at = tick();
        return payment(
                new PaymentAuthorizedV1(
                        payment,
                        PaymentStatus.AUTHORIZED,
                        amount,
                        currency,
                        amount,
                        method,
                        CardBrand.VISA,
                        "4242",
                        at),
                at);
    }

    public EventEnvelope declined() {
        Instant at = tick();
        return payment(
                new PaymentDeclinedV1(
                        payment,
                        PaymentStatus.DECLINED,
                        amount,
                        currency,
                        "insufficient_funds",
                        at),
                at);
    }

    public EventEnvelope failed() {
        Instant at = tick();
        return payment(
                new PaymentFailedV1(
                        payment,
                        PaymentStatus.FAILED,
                        amount,
                        currency,
                        "acquirer_unreachable",
                        at),
                at);
    }

    public EventEnvelope outcomeUnknown() {
        Instant at = tick();
        return payment(
                new PaymentOutcomeUnknownV1(
                        payment, PaymentStatus.OUTCOME_UNKNOWN, amount, currency, at),
                at);
    }

    public EventEnvelope capturePending() {
        Instant at = tick();
        return payment(
                new PaymentCapturePendingV1(
                        payment, PaymentStatus.CAPTURE_PENDING, amount, currency, amount, at),
                at);
    }

    public EventEnvelope captured() {
        Instant at = tick();
        captured = amount;
        return payment(
                new PaymentCapturedV1(
                        payment, PaymentStatus.CAPTURED, amount, currency, amount, at),
                at);
    }

    public EventEnvelope captureFailed() {
        return captureFailed("capture_declined");
    }

    /**
     * A manual capture the bank refused; the merchant may try again (status back to AUTHORIZED).
     */
    public EventEnvelope captureFailed(String code) {
        Instant at = tick();
        return payment(
                new PaymentCaptureFailedV1(
                        payment, PaymentStatus.AUTHORIZED, amount, currency, amount, code, at),
                at);
    }

    public EventEnvelope cancelled(CancellationReason reason, PaymentStatus previous) {
        Instant at = tick();
        return payment(
                new PaymentCancelledV1(
                        payment, PaymentStatus.CANCELLED, amount, currency, reason, at, previous),
                at);
    }

    public EventEnvelope expired(PaymentStatus previous) {
        Instant at = tick();
        return payment(
                new PaymentExpiredV1(
                        payment, PaymentStatus.EXPIRED, amount, currency, at, previous),
                at);
    }

    public EventEnvelope refundCreated(String refund, long refundAmount) {
        Instant at = tick();
        return payment(new RefundCreatedV1(refund, payment, refundAmount, currency, at, null), at);
    }

    public EventEnvelope refundSucceeded(String refund, long refundAmount) {
        Instant at = tick();
        refunded += refundAmount;
        return payment(
                new RefundSucceededV1(
                        refund,
                        payment,
                        refundAmount,
                        currency,
                        payment + ":refund:1",
                        refunded == captured
                                ? PaymentStatus.REFUNDED
                                : PaymentStatus.PARTIALLY_REFUNDED,
                        refunded,
                        at),
                at);
    }

    public EventEnvelope refundFailed(String refund, long refundAmount) {
        Instant at = tick();
        return payment(
                new RefundFailedV1(refund, payment, refundAmount, currency, "refund_declined", at),
                at);
    }

    /** The ledger books the last payment event (a capture): fee {@code fee}, the rest net. */
    public EventEnvelope ledgerCapture(long fee) {
        Instant at = tick();
        return ledger(
                new LedgerEntryPostedV1(
                        PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                        LedgerEntryType.PAYMENT_CAPTURE,
                        payment,
                        currency,
                        captured,
                        fee,
                        captured - fee,
                        lines(captured),
                        at,
                        null),
                at);
    }

    /** The ledger books the last payment event (a refund): no fee comes back. */
    public EventEnvelope ledgerRefund(String refund, long refundAmount) {
        return ledgerRefund(refund, refundAmount, 0);
    }

    /**
     * A refund entry with a fee. Today's posting rules never charge one (Phase 9), but the contract
     * allows it, and the read model must add whatever the ledger booked.
     */
    public EventEnvelope ledgerRefund(String refund, long refundAmount, long fee) {
        Instant at = tick();
        return ledger(
                new LedgerEntryPostedV1(
                        PublicIds.newId(IdPrefix.JOURNAL_ENTRY),
                        LedgerEntryType.PAYMENT_REFUND,
                        payment,
                        currency,
                        refundAmount,
                        fee,
                        refundAmount - fee,
                        lines(refundAmount),
                        at,
                        refund),
                at);
    }

    /**
     * A whole automatic-capture payment with {@code refunds} (amounts), ledger entries included.
     */
    public List<EventEnvelope> capturedWithRefunds(long fee, long... refunds) {
        List<EventEnvelope> events = new ArrayList<>();
        events.add(created(CaptureMethod.AUTOMATIC));
        events.add(authorizationPending(CaptureMethod.AUTOMATIC));
        events.add(authorized(CaptureMethod.AUTOMATIC));
        events.add(capturePending());
        events.add(captured());
        events.add(ledgerCapture(fee));
        for (long r : refunds) {
            String refund = PublicIds.newId(IdPrefix.REFUND);
            events.add(refundCreated(refund, r));
            events.add(refundSucceeded(refund, r));
            events.add(ledgerRefund(refund, r));
        }
        return events;
    }

    public static String newRefund() {
        return PublicIds.newId(IdPrefix.REFUND);
    }

    private List<LedgerLine> lines(long value) {
        return List.of(
                new LedgerLine(
                        "acquirer_receivable:" + currency + ":test", LedgerDirection.DEBIT, value),
                new LedgerLine(
                        "merchant_payable:" + currency + ":test", LedgerDirection.CREDIT, value));
    }

    private Instant tick() {
        clock = clock.plusSeconds(1);
        return clock;
    }

    private EventEnvelope payment(EventPayload data, Instant at) {
        version++;
        lastPaymentEventVersion = version;
        return envelope(data, version, at, "payment-service");
    }

    private EventEnvelope ledger(EventPayload data, Instant at) {
        return envelope(data, lastPaymentEventVersion, at, "ledger-service");
    }

    private EventEnvelope envelope(EventPayload data, long v, Instant at, String producer) {
        return EventEnvelope.builder(data)
                .aggregateVersion(v)
                .merchantId(merchant)
                .livemode(livemode)
                .occurredAt(at)
                .producer(producer)
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(null)
                .build();
    }
}

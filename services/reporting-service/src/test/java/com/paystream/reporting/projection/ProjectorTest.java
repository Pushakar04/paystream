package com.paystream.reporting.projection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.events.EventEnvelope;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.reporting.support.TestPayment;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProjectorTest {

    static final Instant T0 = Instant.parse("2026-12-01T18:29:57Z");

    final TestPayment p = new TestPayment(5_000, T0);

    static PaymentRow fold(List<EventEnvelope> events) {
        PaymentRow row = null;
        for (EventEnvelope e : events) {
            row = Projector.apply(row, e);
        }
        return row;
    }

    @Test
    void aCreatedPaymentIsListedAndCountedInTheQuarterOfItsCreation() {
        EventEnvelope created = p.created(CaptureMethod.MANUAL); // 18:29:58

        PaymentRow row = Projector.apply(null, created);

        assertThat(row.status()).isEqualTo("CREATED");
        assertThat(row.statusVersion()).isZero();
        assertThat(row.amount()).isEqualTo(5_000);
        assertThat(row.currency()).isEqualTo("INR");
        assertThat(row.captureMethod()).isEqualTo("MANUAL");
        assertThat(row.paymentMethodType()).isEqualTo("card");
        assertThat(row.createdAt()).isEqualTo(Instant.parse("2026-12-01T18:29:58Z"));
        assertThat(row.lastEventAt()).isEqualTo(row.createdAt());
        StatsDelta d = Projector.stats(created).orElseThrow();
        assertThat(d.bucketStart()).isEqualTo(Instant.parse("2026-12-01T18:15:00Z"));
        assertThat(d.createdCount()).isOne();
        assertThat(d.capturedCount() + d.authorizedCount() + d.refundedCount()).isZero();
    }

    @Test
    void aCapturedPaymentWithARefundCarriesTheLedgersFeeAndNet() {
        List<EventEnvelope> events = p.capturedWithRefunds(100, 2_000);

        PaymentRow row = fold(events);

        assertThat(row.status()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(row.amountAuthorized()).isEqualTo(5_000);
        assertThat(row.amountCaptured()).isEqualTo(5_000);
        assertThat(row.amountRefunded()).isEqualTo(2_000);
        assertThat(row.feeAmount()).isEqualTo(100);
        assertThat(row.netAmount()).as("4 900 booked, 2 000 given back").isEqualTo(2_900);
        assertThat(row.cardBrand()).isEqualTo("visa");
        assertThat(row.cardLast4()).isEqualTo("4242");
        assertThat(row.capturedAt()).isNotNull().isAfter(row.authorizedAt());
        assertThat(row.lastEventAt()).isEqualTo(events.getLast().occurredAt());
    }

    @Test
    void aFullRefundCanTakeTheNetBelowZeroBecauseTheFeeIsKept() {
        PaymentRow row = fold(p.capturedWithRefunds(100, 5_000));

        assertThat(row.status()).isEqualTo("REFUNDED");
        assertThat(row.netAmount()).isEqualTo(-100);
    }

    @Test
    void aCaptureReplayedFromTheDltAfterARefundDoesNotMoveTheStatusBack() {
        List<EventEnvelope> events = p.capturedWithRefunds(100, 2_000);
        EventEnvelope captured = events.get(4);
        List<EventEnvelope> late = new java.util.ArrayList<>(events);
        late.remove(captured);
        late.add(captured); // t0 parked, t1 refund applied, t2 replayed

        PaymentRow row = fold(late);

        assertThat(row.status()).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(row.amountCaptured()).isEqualTo(5_000);
        assertThat(row).isEqualTo(fold(events));
    }

    @Test
    void aLedgerEntryBeforeThePaymentsEventsLeavesAStubThatTheyComplete() {
        List<EventEnvelope> events = p.capturedWithRefunds(100);
        EventEnvelope ledger = events.get(5);

        PaymentRow stub = Projector.apply(null, ledger);

        assertThat(stub.status()).isNull();
        assertThat(stub.feeAmount()).isEqualTo(100);
        assertThat(stub.currency()).isEqualTo("INR");
        PaymentRow row = stub;
        for (EventEnvelope e : events.subList(0, 5)) {
            row = Projector.apply(row, e);
        }
        assertThat(row).isEqualTo(fold(events));
    }

    @Test
    void theFailureCodeIsTheNewestOnesWhateverTheOrder() {
        EventEnvelope created = p.created(CaptureMethod.MANUAL);
        EventEnvelope authorized = p.authorized(CaptureMethod.MANUAL);
        EventEnvelope captureFailed = p.captureFailed();
        EventEnvelope cancelled =
                p.cancelled(CancellationReason.CAPTURE_FAILED, PaymentStatus.AUTHORIZED);

        PaymentRow inOrder = fold(List.of(created, authorized, captureFailed, cancelled));
        PaymentRow shuffled = fold(List.of(cancelled, captureFailed, created, authorized));

        assertThat(inOrder.status()).isEqualTo("CANCELLED");
        assertThat(inOrder.failureCode()).isEqualTo("capture_declined");
        assertThat(shuffled).isEqualTo(inOrder);
    }

    @Test
    void aRetriedManualCaptureKeepsTheNewestRefusalsCodeWhateverTheOrder() {
        EventEnvelope created = p.created(CaptureMethod.MANUAL);
        EventEnvelope authorized = p.authorized(CaptureMethod.MANUAL);
        EventEnvelope first = p.captureFailed("insufficient_funds");
        EventEnvelope second = p.captureFailed("capture_window_closed");

        PaymentRow inOrder = fold(List.of(created, authorized, first, second));
        PaymentRow shuffled = fold(List.of(second, created, first, authorized));

        assertThat(inOrder.failureCode()).isEqualTo("capture_window_closed");
        assertThat(inOrder.failureVersion()).isEqualTo(3);
        assertThat(shuffled).isEqualTo(inOrder);
    }

    @Test
    void feesAddUpPerLedgerEntryWhateverTheOrder() {
        List<EventEnvelope> events = new java.util.ArrayList<>(p.capturedWithRefunds(100));
        String refund = TestPayment.newRefund();
        events.add(p.refundCreated(refund, 1_000));
        events.add(p.refundSucceeded(refund, 1_000));
        EventEnvelope refundEntry = p.ledgerRefund(refund, 1_000, 7);
        events.add(refundEntry);
        List<EventEnvelope> refundEntryFirst = new java.util.ArrayList<>(events);
        refundEntryFirst.remove(refundEntry);
        refundEntryFirst.addFirst(refundEntry);

        assertThat(fold(events).feeAmount()).isEqualTo(107);
        assertThat(fold(events).netAmount()).isEqualTo(4_900 - 993);
        assertThat(fold(refundEntryFirst)).isEqualTo(fold(events));
    }

    @Test
    void eachOutcomeCountsInTheQuarterOfItsOwnTime() {
        assertThat(Projector.stats(p.created(CaptureMethod.AUTOMATIC)).orElseThrow().createdCount())
                .isOne();
        assertThat(
                        Projector.stats(p.authorized(CaptureMethod.AUTOMATIC))
                                .orElseThrow()
                                .authorizedCount())
                .isOne();
        assertThat(Projector.stats(p.declined()).orElseThrow().declinedCount()).isOne();
        assertThat(Projector.stats(p.failed()).orElseThrow().failedCount()).isOne();
        StatsDelta captured = Projector.stats(p.captured()).orElseThrow();
        assertThat(captured.capturedCount()).isOne();
        assertThat(captured.capturedAmount()).isEqualTo(5_000);
        assertThat(captured.bucketStart()).isEqualTo(Instant.parse("2026-12-01T18:30:00Z"));
        StatsDelta fee = Projector.stats(p.ledgerCapture(100)).orElseThrow();
        assertThat(fee.feeAmount()).isEqualTo(100);
        assertThat(fee.capturedCount())
                .as("the capture counts once, from payment.captured")
                .isZero();
        String refund = TestPayment.newRefund();
        assertThat(Projector.stats(p.refundCreated(refund, 700))).isEmpty();
        StatsDelta refunded = Projector.stats(p.refundSucceeded(refund, 700)).orElseThrow();
        assertThat(refunded.refundedCount()).isOne();
        assertThat(refunded.refundedAmount()).isEqualTo(700);
        assertThat(Projector.stats(p.ledgerRefund(refund, 700)))
                .as("a refund entry has no fee: nothing to add")
                .isEmpty();
        assertThat(Projector.stats(p.outcomeUnknown())).as("not an outcome").isEmpty();
        assertThat(Projector.stats(p.capturePending())).isEmpty();
    }

    @Test
    void anOlderEventOfTheSameVersionDoesNotOverwriteTheStatus() {
        EventEnvelope created = p.created(CaptureMethod.AUTOMATIC);
        EventEnvelope pending = p.authorizationPending(CaptureMethod.AUTOMATIC);

        PaymentRow row = fold(List.of(created, pending, created));

        assertThat(row.status()).isEqualTo("AUTHORIZATION_PENDING");
        assertThat(row.statusVersion()).isOne();
    }

    @Test
    void aStatusThisBuildDoesNotKnowIsRejectedForTheDlt() {
        EventEnvelope created = p.created(CaptureMethod.AUTOMATIC);
        PaymentCreatedV1 d = (PaymentCreatedV1) created.data();
        EventEnvelope future =
                EventEnvelope.builder(
                                new PaymentCreatedV1(
                                        d.paymentId(),
                                        PaymentStatus.UNKNOWN,
                                        d.amount(),
                                        d.currency(),
                                        d.captureMethod(),
                                        d.paymentMethodType(),
                                        d.expiresAt(),
                                        d.createdAt()))
                        .aggregateVersion(0)
                        .merchantId(created.merchantId())
                        .livemode(false)
                        .occurredAt(created.occurredAt())
                        .producer("payment-service")
                        .correlationId(created.correlationId())
                        .build();

        assertThatThrownBy(() -> Projector.apply(null, future))
                .isInstanceOf(UnprojectableEventException.class);
    }

    @Test
    void aLedgerEntryTypeThisBuildDoesNotKnowIsRejectedForTheDlt() {
        p.capturedWithRefunds(100);
        EventEnvelope capture = p.ledgerCapture(100);
        LedgerEntryPostedV1 d = (LedgerEntryPostedV1) capture.data();
        EventEnvelope future =
                EventEnvelope.builder(
                                new LedgerEntryPostedV1(
                                        d.journalEntryId(),
                                        LedgerEntryType.UNKNOWN,
                                        d.paymentId(),
                                        d.currency(),
                                        d.amount(),
                                        d.fee(),
                                        d.net(),
                                        d.lines(),
                                        d.effectiveAt(),
                                        null))
                        .aggregateVersion(capture.aggregateVersion())
                        .merchantId(capture.merchantId())
                        .livemode(false)
                        .occurredAt(capture.occurredAt())
                        .producer("ledger-service")
                        .correlationId(capture.correlationId())
                        .build();

        assertThatThrownBy(() -> Projector.apply(null, future))
                .isInstanceOf(UnprojectableEventException.class);
    }

    @Test
    void bucketsStartOnTheQuarterHourInUtc() {
        assertThat(StatsDelta.bucketOf(Instant.parse("2026-12-01T18:44:59.999Z")))
                .isEqualTo(Instant.parse("2026-12-01T18:30:00Z"));
        assertThat(StatsDelta.bucketOf(Instant.parse("2026-12-01T18:45:00Z")))
                .isEqualTo(Instant.parse("2026-12-01T18:45:00Z"));
        assertThat(StatsDelta.bucketOf(Instant.parse("1969-12-31T23:59:59Z")))
                .isEqualTo(Instant.parse("1969-12-31T23:45:00Z"));
        assertThatThrownBy(() ->
                        new StatsDelta(
                                null,
                                false,
                                "INR",
                                Instant.parse("2026-12-01T18:31:00Z"),
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0,
                                0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

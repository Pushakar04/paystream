package com.paystream.ledger.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.DecodeResult;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.payment.PaymentAuthorizedV1;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundSucceededV1;
import com.paystream.ledger.messaging.LedgerTopics;
import com.paystream.ledger.support.AbstractLedgerIT;
import com.paystream.test.outbox.OutboxTable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The consumer end to end: payment events in on Kafka, journal entries in MySQL, {@code
 * ledger.entry_posted} out on Kafka through the outbox. Each test uses its own merchant and
 * payment, so tests share the topics without seeing each other's data.
 */
class PaymentEventsIT extends AbstractLedgerIT {

    private final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    private final String payment = PublicIds.newId(IdPrefix.PAYMENT);

    @Test
    void aCaptureIsBookedAndAnnounced() {
        EventEnvelope captured = captured(merchant, payment, 125_000);

        publish(captured);

        EventEnvelope posted =
                awaitOne(LedgerTopics.LEDGER_EVENTS, e -> payment.equals(e.aggregateId()));
        assertThat(posted.type()).isEqualTo(EventType.LEDGER_ENTRY_POSTED_V1);
        assertThat(posted.causationId()).isEqualTo(captured.eventId());
        assertThat(posted.aggregateVersion()).isEqualTo(4);
        LedgerEntryPostedV1 data = (LedgerEntryPostedV1) posted.data();
        assertThat(data.amount()).isEqualTo(125_000);
        assertThat(data.fee()).isEqualTo(2_500);
        assertThat(data.net()).isEqualTo(122_500);
        assertThat(entriesFor(payment)).isEqualTo(1);
        assertThat(merchantBalance()).isEqualTo(122_500);
    }

    @Test
    void theSameEventDeliveredTwiceIsBookedOnce() { // exit criterion: the inbox
        EventEnvelope captured = captured(merchant, payment, 50_000);

        publish(captured);
        publish(captured);
        afterBoth();

        assertThat(entriesFor(payment)).isEqualTo(1);
        assertThat(processed(captured)).isEqualTo(1);
        assertThat(OutboxTable.events(jdbc, IdPrefix.PAYMENT, payment)).hasSize(1);
        assertThat(merchantBalance()).isEqualTo(49_000);
    }

    @Test
    void theSameCaptureUnderANewEventIdIsBookedOnce() { // the second lock: the idempotency key
        EventEnvelope first = captured(merchant, payment, 50_000);
        EventEnvelope again = reissued(first);

        publish(first);
        publish(again);
        afterBoth();

        assertThat(processed(first)).isEqualTo(1);
        assertThat(processed(again)).isEqualTo(1); // seen, then found already booked
        assertThat(entriesFor(payment)).isEqualTo(1);
        assertThat(OutboxTable.events(jdbc, IdPrefix.PAYMENT, payment)).hasSize(1);
    }

    @Test
    void theSameCaptureWithAnotherAmountIsDeadLettered() {
        EventEnvelope first = captured(merchant, payment, 50_000);
        EventEnvelope conflicting = captured(merchant, payment, 60_000);

        publish(first);
        publish(conflicting);

        awaitDeadLetter(conflicting);
        assertThat(entriesFor(payment)).isEqualTo(1);
        assertThat(processed(conflicting)).isZero(); // rolled back with the failed booking
        assertThat(merchantBalance()).isEqualTo(49_000);
    }

    @Test
    void otherPaymentEventsAreSkippedWithoutTouchingTheDatabase() {
        EventEnvelope captured = captured(merchant, payment, 10_000);
        EventEnvelope authorized = otherType(captured);

        publish(authorized);
        publish(captured); // same key, same partition: handled after the skipped one
        awaitOne(LedgerTopics.LEDGER_EVENTS, e -> payment.equals(e.aggregateId()));

        assertThat(processed(authorized)).isZero();
    }

    @Test
    void undecodableBytesAndAnUnknownCaptureVersionAreDeadLettered() {
        byte[] garbage = ("not json " + payment).getBytes(StandardCharsets.UTF_8);
        EventEnvelope captured = captured(merchant, payment, 10_000);
        byte[] v2 =
                new String(CODEC.encode(captured), StandardCharsets.UTF_8)
                        .replace("\"event_version\":1", "\"event_version\":2")
                        .getBytes(StandardCharsets.UTF_8);
        assertThat(CODEC.decode(v2)).isInstanceOf(DecodeResult.Unknown.class);

        publishRaw(payment, garbage);
        publishRaw(payment, v2);

        awaitRecords(LedgerTopics.DLT, r -> Arrays.equals(r.value(), garbage));
        awaitRecords(LedgerTopics.DLT, r -> Arrays.equals(r.value(), v2));
        assertThat(entriesFor(payment)).isZero(); // never silently booked, never silently lost
    }

    @Test
    void anUnknownEventTypeIsSkipped() {
        EventEnvelope captured = captured(merchant, payment, 10_000);
        byte[] unknown =
                new String(CODEC.encode(otherType(captured)), StandardCharsets.UTF_8)
                        .replaceFirst(
                                "\"event_type\":\"[a-z_.]+\"",
                                "\"event_type\":\"payment.disputed\"")
                        .getBytes(StandardCharsets.UTF_8);
        assertThat(CODEC.decode(unknown)).isInstanceOf(DecodeResult.Unknown.class);

        publishRaw(payment, unknown);
        publish(captured); // behind it on the partition: proves the consumer moved past it

        awaitOne(LedgerTopics.LEDGER_EVENTS, e -> payment.equals(e.aggregateId()));
        assertThat(entriesFor(payment)).isEqualTo(1);
    }

    /**
     * Phase 9 §2.6, §6.1 t4: a refund is booked after its capture (same key, same partition),
     * announced with its refund id, and reduces the merchant's payable. The fee is kept.
     */
    @Test
    void aRefundIsBookedAfterItsCaptureAndAnnounced() {
        publish(captured(merchant, payment, 125_000));
        EventEnvelope refunded = refunded(PublicIds.newId(IdPrefix.REFUND), 40_000, 40_000);

        publish(refunded);

        EventEnvelope posted = awaitOne(LedgerTopics.LEDGER_EVENTS, this::isRefundEntry);
        LedgerEntryPostedV1 data = (LedgerEntryPostedV1) posted.data();
        assertThat(data.refundId()).isEqualTo(((RefundSucceededV1) refunded.data()).refundId());
        assertThat(data.amount()).isEqualTo(40_000);
        assertThat(data.fee()).isZero();
        assertThat(posted.causationId()).isEqualTo(refunded.eventId());
        assertThat(entriesFor(payment)).isEqualTo(2);
        assertThat(merchantBalance()).isEqualTo(122_500 - 40_000);

        publish(reissued(refunded)); // the same refund announced again: booked once
        afterBoth();
        assertThat(entriesFor(payment)).isEqualTo(2);
    }

    /** F9-m, P9-6: a full refund costs the merchant the fee: its payable goes negative. */
    @Test
    void aFullRefundLeavesThePayableNegative() {
        publish(captured(merchant, payment, 125_000));
        publish(refunded(PublicIds.newId(IdPrefix.REFUND), 125_000, 125_000));

        awaitOne(LedgerTopics.LEDGER_EVENTS, this::isRefundEntry);
        assertThat(merchantBalance()).isEqualTo(-2_500);
    }

    private boolean isRefundEntry(EventEnvelope e) {
        return payment.equals(e.aggregateId())
                && ((LedgerEntryPostedV1) e.data()).entryType() == LedgerEntryType.PAYMENT_REFUND;
    }

    /** {@code refund.succeeded} as payment-service writes it, after the capture (version 6). */
    private EventEnvelope refunded(String refundId, long amount, long totalRefunded) {
        Instant now = Instant.now();
        return EventEnvelope.builder(
                        new RefundSucceededV1(
                                refundId,
                                payment,
                                amount,
                                "INR",
                                payment + ":refund:1",
                                totalRefunded == 125_000
                                        ? PaymentStatus.REFUNDED
                                        : PaymentStatus.PARTIALLY_REFUNDED,
                                totalRefunded,
                                now))
                .aggregateVersion(6)
                .merchantId(merchant)
                .livemode(false)
                .occurredAt(now)
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(PublicIds.newId(IdPrefix.EVENT))
                .build();
    }

    /**
     * Publishes a capture of another payment under this payment's key (same partition, handled
     * strictly after what was published before) and waits until it is booked.
     */
    private void afterBoth() {
        String other = PublicIds.newId(IdPrefix.PAYMENT);
        // another merchant too, so this test's balance is untouched
        String otherMerchant = PublicIds.newId(IdPrefix.MERCHANT);
        publishRaw(payment, CODEC.encode(captured(otherMerchant, other, 1_000)));
        awaitOne(LedgerTopics.LEDGER_EVENTS, e -> other.equals(e.aggregateId()));
    }

    private void awaitDeadLetter(EventEnvelope event) {
        awaitRecords(
                LedgerTopics.DLT,
                r ->
                        CODEC.decode(r.value()) instanceof DecodeResult.Decoded(var e)
                                && e.eventId().equals(event.eventId()));
    }

    private int processed(EventEnvelope event) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class,
                LedgerTopics.GROUP,
                bytes(PublicIds.decode(IdPrefix.EVENT, event.eventId())));
    }

    private long merchantBalance() {
        List<Long> balances =
                jdbc.queryForList(
                        "SELECT b.balance FROM account_balances b JOIN accounts a ON a.id ="
                                + " b.account_id WHERE a.code = ?",
                        Long.class,
                        "merchant_payable:" + merchant + ":INR:test");
        return balances.isEmpty() ? 0 : balances.getFirst();
    }

    /** Payment-service re-emitting the same capture (e.g. after a relay crash): new event id. */
    private static EventEnvelope reissued(EventEnvelope e) {
        return EventEnvelope.builder(e.data())
                .aggregateVersion(e.aggregateVersion())
                .merchantId(e.merchantId())
                .livemode(e.livemode())
                .occurredAt(e.occurredAt())
                .producer(e.producer())
                .correlationId(e.correlationId())
                .causationId(e.causationId())
                .build();
    }

    /** {@code payment.authorized} of the same payment: something the ledger doesn't book. */
    private static EventEnvelope otherType(EventEnvelope captured) {
        PaymentCapturedV1 c = (PaymentCapturedV1) captured.data();
        return EventEnvelope.builder(
                        new PaymentAuthorizedV1(
                                c.paymentId(),
                                PaymentStatus.AUTHORIZED,
                                c.amount(),
                                c.currency(),
                                c.amount(),
                                CaptureMethod.MANUAL,
                                CardBrand.VISA,
                                "4242",
                                c.capturedAt()))
                .aggregateVersion(3)
                .merchantId(captured.merchantId())
                .livemode(false)
                .occurredAt(captured.occurredAt())
                .producer("payment-service")
                .correlationId(captured.correlationId())
                .causationId(null)
                .build();
    }
}

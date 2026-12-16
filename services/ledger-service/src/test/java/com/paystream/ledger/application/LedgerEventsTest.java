package com.paystream.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.id.UuidV7;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.ledger.domain.CaptureFact;
import com.paystream.ledger.domain.FeeSchedule;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.PostingRules;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

/** {@code ledger.entry_posted} as built from a posted entry and the event that caused it. */
class LedgerEventsTest {

    private static final String MERCHANT = PublicIds.newId(IdPrefix.MERCHANT);
    private static final String PAYMENT = PublicIds.newId(IdPrefix.PAYMENT);
    private static final Instant CAPTURED_AT = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    @Test
    void carriesTheNumbersTheLinesAndTheChainBackToThePaymentEvent() {
        EventEnvelope source = captured(125_000);
        JournalEntry entry = entryFor(source, 125_000);
        Instant now = CAPTURED_AT.plusSeconds(1);

        EventEnvelope event = LedgerEvents.posted(entry, source, now);

        assertThat(event.type()).isEqualTo(EventType.LEDGER_ENTRY_POSTED_V1);
        assertThat(event.aggregateId()).isEqualTo(PAYMENT); // keyed with the payment's events
        assertThat(event.aggregateVersion()).isEqualTo(4); // the payment version it reflects
        assertThat(event.merchantId()).isEqualTo(MERCHANT);
        assertThat(event.livemode()).isFalse();
        assertThat(event.producer()).isEqualTo("ledger-service");
        assertThat(event.causationId()).isEqualTo(source.eventId());
        assertThat(event.correlationId()).isEqualTo(source.correlationId());
        assertThat(event.occurredAt()).isEqualTo(now);

        LedgerEntryPostedV1 data = (LedgerEntryPostedV1) event.data();
        assertThat(data.journalEntryId())
                .isEqualTo(PublicIds.encode(IdPrefix.JOURNAL_ENTRY, entry.id()));
        assertThat(data.entryType()).isEqualTo(LedgerEntryType.PAYMENT_CAPTURE);
        assertThat(data.paymentId()).isEqualTo(PAYMENT);
        assertThat(data.amount()).isEqualTo(125_000);
        assertThat(data.fee()).isEqualTo(2_500); // 2 % of ₹1,250.00
        assertThat(data.net()).isEqualTo(122_500);
        assertThat(data.effectiveAt()).isEqualTo(CAPTURED_AT);
        assertThat(data.lines())
                .extracting(l -> l.account() + " " + l.direction() + " " + l.amount())
                .containsExactly(
                        "acquirer_receivable:INR:test DEBIT 125000",
                        "merchant_payable:" + MERCHANT + ":INR:test CREDIT 122500",
                        "fee_revenue:INR:test CREDIT 2500");
    }

    @Test
    void aFeeThatRoundsToZeroHasNoLineAndTheMerchantGetsEverything() {
        EventEnvelope source = captured(24); // 2 % of 24 paise = 0.48, rounds to 0

        LedgerEntryPostedV1 data =
                (LedgerEntryPostedV1)
                        LedgerEvents.posted(entryFor(source, 24), source, CAPTURED_AT).data();

        assertThat(data.fee()).isZero();
        assertThat(data.net()).isEqualTo(24);
        assertThat(data.lines()).hasSize(2);
        assertThat(data.lines())
                .filteredOn(l -> l.direction() == LedgerDirection.CREDIT)
                .singleElement()
                .satisfies(l -> assertThat(l.account()).startsWith("merchant_payable:"));
    }

    private static EventEnvelope captured(long amount) {
        return EventEnvelope.builder(
                        new PaymentCapturedV1(
                                PAYMENT,
                                PaymentStatus.CAPTURED,
                                amount,
                                "INR",
                                amount,
                                CAPTURED_AT))
                .aggregateVersion(4)
                .merchantId(MERCHANT)
                .livemode(false)
                .occurredAt(CAPTURED_AT)
                .producer("payment-service")
                .correlationId(PublicIds.newId(IdPrefix.REQUEST))
                .causationId(PublicIds.newId(IdPrefix.EVENT))
                .build();
    }

    private static JournalEntry entryFor(EventEnvelope source, long amount) {
        return PostingRules.capture(
                UuidV7.next(),
                new CaptureFact(
                        PAYMENT, MERCHANT, amount, "INR", false, CAPTURED_AT, source.eventId()),
                new FeeSchedule(200));
    }
}

package com.paystream.ledger.application;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.ledger.LedgerDirection;
import com.paystream.events.ledger.LedgerEntryPostedV1;
import com.paystream.events.ledger.LedgerEntryType;
import com.paystream.events.ledger.LedgerLine;
import com.paystream.events.refund.RefundSucceededV1;
import com.paystream.ledger.domain.AccountType;
import com.paystream.ledger.domain.EntryType;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.Line;
import java.time.Instant;

/** Builds {@code ledger.entry_posted} for a booked entry (design §5.3, P8-8). */
public final class LedgerEvents {

    public static final String PRODUCER = "ledger-service";

    /**
     * @param source the payment event that was booked: its payment version becomes this event's
     *     {@code aggregate_version}, its id the {@code causation_id}, its request the {@code
     *     correlation_id}
     */
    public static EventEnvelope posted(JournalEntry entry, EventEnvelope source, Instant now) {
        long fee = amountOn(entry, AccountType.FEE_REVENUE);
        LedgerEntryPostedV1 data =
                new LedgerEntryPostedV1(
                        PublicIds.encode(IdPrefix.JOURNAL_ENTRY, entry.id()),
                        type(entry.type()),
                        entry.referenceId(),
                        entry.currency(),
                        entry.total(),
                        fee,
                        entry.total() - fee,
                        entry.lines().stream().map(LedgerEvents::line).toList(),
                        entry.effectiveAt(),
                        source.data() instanceof RefundSucceededV1 r ? r.refundId() : null);
        return EventEnvelope.builder(data)
                .aggregateVersion(source.aggregateVersion())
                .merchantId(entry.merchantId())
                .livemode(entry.livemode())
                .occurredAt(now)
                .producer(PRODUCER)
                .correlationId(source.correlationId())
                .causationId(source.eventId())
                .build();
    }

    private static long amountOn(JournalEntry entry, AccountType type) {
        return entry.lines().stream()
                .filter(l -> l.account().type() == type)
                .mapToLong(Line::amount)
                .sum();
    }

    private static LedgerEntryType type(EntryType type) {
        return switch (type) {
            case PAYMENT_CAPTURE -> LedgerEntryType.PAYMENT_CAPTURE;
            case PAYMENT_REFUND -> LedgerEntryType.PAYMENT_REFUND;
        };
    }

    private static LedgerLine line(Line l) {
        return new LedgerLine(
                l.account().code(), LedgerDirection.valueOf(l.direction().name()), l.amount());
    }

    private LedgerEvents() {}
}

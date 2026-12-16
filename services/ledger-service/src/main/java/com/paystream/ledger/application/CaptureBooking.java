package com.paystream.ledger.application;

import com.paystream.common.id.UuidV7;
import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.PaymentCapturedV1;
import com.paystream.inbox.Inbox;
import com.paystream.ledger.domain.CaptureFact;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.domain.LedgerViolation;
import com.paystream.ledger.domain.PostingRules;
import com.paystream.ledger.messaging.LedgerTopics;
import com.paystream.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Books one {@code payment.captured} (design §6.1, §6.2): one transaction holds
 *
 * <ol>
 *   <li>the <b>inbox</b> row: the same event delivered twice is a no-op (first lock);
 *   <li>the <b>posting</b>: the same capture from another event is a no-op (second lock, the
 *       idempotency key); the same capture with other numbers is a conflict, dead-lettered;
 *   <li>{@code ledger.entry_posted} in the <b>outbox</b>, only when an entry was really posted.
 * </ol>
 *
 * All three commit together or not at all, so the event is announced exactly when the entry exists,
 * and a crash before the commit leaves nothing behind but a redelivery.
 */
@Service
public class CaptureBooking {

    private final Inbox inbox;
    private final PostingService posting;
    private final OutboxWriter outbox;
    private final LedgerProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public CaptureBooking(
            Inbox inbox,
            PostingService posting,
            OutboxWriter outbox,
            LedgerProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.inbox = inbox;
        this.posting = posting;
        this.outbox = outbox;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    @Transactional
    public PostingResult book(EventEnvelope event) {
        if (!inbox.firstTime(LedgerTopics.GROUP, event.eventId())) {
            meters.counter("paystream.ledger.entries.duplicate", "reason", "inbox").increment();
            return PostingResult.DUPLICATE;
        }
        PaymentCapturedV1 captured = (PaymentCapturedV1) event.data();
        if (event.livemode() == null) {
            throw new LedgerViolation("payment event " + event.eventId() + " has no livemode");
        }
        JournalEntry entry =
                PostingRules.capture(
                        UuidV7.next(),
                        new CaptureFact(
                                captured.paymentId(),
                                event.merchantId(),
                                captured.amountCaptured(),
                                captured.currency(),
                                event.livemode(),
                                captured.capturedAt(),
                                event.eventId()),
                        properties.fees());
        PostingResult result = posting.post(entry);
        if (result == PostingResult.POSTED) {
            outbox.append(LedgerEvents.posted(entry, event, clock.instant()));
        }
        return result;
    }
}

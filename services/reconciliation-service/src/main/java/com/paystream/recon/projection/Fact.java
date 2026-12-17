package com.paystream.recon.projection;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** What one event tells reconciliation, ready to upsert into a projection (phase-09 §2.9). */
public sealed interface Fact {

    /** Our side's view of an operation, from authorization-service. */
    enum OurStatus {
        SUCCEEDED,
        DECLINED,
        FAILED,
        UNKNOWN
    }

    /** Whose payment it is. */
    record Payment(UUID paymentId, UUID merchantId, boolean livemode) implements Fact {}

    /**
     * An authorization reply: our last known outcome of one bank request.
     *
     * @param amount {@code null} when the reply carries none (declines, failures, voids, unknown)
     * @param businessDate the reply's UTC date: the D of the D+1 rule
     */
    record Operation(
            String requestId,
            UUID paymentId,
            String operation,
            OurStatus status,
            Long amount,
            LocalDate businessDate,
            Instant at,
            UUID eventId)
            implements Fact {}

    enum MovementKind {
        CAPTURE,
        REFUND
    }

    /**
     * Money payment-service says moved.
     *
     * @param reference the payment (capture) or the refund
     * @param requestId the bank request, for refunds ({@code payment.captured} doesn't carry it)
     */
    record Movement(
            MovementKind kind,
            UUID reference,
            UUID paymentId,
            String requestId,
            long amount,
            Instant occurredAt)
            implements Fact {}

    /**
     * An entry in the books.
     *
     * @param reference the payment (capture entry) or the refund (refund entry)
     */
    record Posting(
            String entryType, UUID reference, UUID paymentId, UUID journalEntryId, long amount)
            implements Fact {}
}

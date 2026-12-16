package com.paystream.ledger.domain;

import java.time.Instant;

/**
 * What the ledger needs to know about a capture: the facts of {@code payment.captured} and its
 * envelope. Validation happens where the entry is built ({@link JournalEntry}).
 *
 * @param amountCaptured what the acquirer captured; for a partial manual capture, less than the
 *     payment's amount (P7-12). The authorized rest is released, not booked
 */
public record CaptureFact(
        String paymentId,
        String merchantId,
        long amountCaptured,
        String currency,
        boolean livemode,
        Instant capturedAt,
        String sourceEventId) {}

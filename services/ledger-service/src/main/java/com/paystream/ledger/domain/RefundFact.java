package com.paystream.ledger.domain;

import java.time.Instant;

/**
 * What the ledger needs to know about a refund the bank made: the facts of {@code refund.succeeded}
 * and its envelope (Phase 9 design §2.6).
 */
public record RefundFact(
        String refundId,
        String paymentId,
        String merchantId,
        long amount,
        String currency,
        boolean livemode,
        Instant refundedAt,
        String sourceEventId) {}

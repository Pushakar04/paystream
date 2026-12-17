package com.paystream.recon.matching;

import com.paystream.events.reconciliation.DiscrepancyKind;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A difference a run can't explain. One per (kind, request id).
 *
 * @param refundId set for refund operations whose refund is known
 * @param businessDate the file's date, or our operation's date when the bank has no record
 */
public record Finding(
        DiscrepancyKind kind,
        String requestId,
        UUID paymentId,
        UUID refundId,
        LocalDate businessDate,
        Long bankAmount,
        Long ourAmount) {}

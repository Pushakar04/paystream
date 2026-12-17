package com.paystream.payment.domain;

/**
 * What Paystream is doing about a PENDING refund (Phase 9 design §2.3, as built §13.2). The
 * merchant only sees {@code pending}: they can't act on the difference (P9-5).
 */
public enum RefundStep {
    /** The refund command is in flight (or about to be, in the creating transaction). */
    REFUND,
    /** The bank's answer was unknown: an inquiry is due or awaited. */
    INQUIRE,
    /** The inquiry budget is spent: reconciliation (9d) or a person ends it. */
    STUCK
}

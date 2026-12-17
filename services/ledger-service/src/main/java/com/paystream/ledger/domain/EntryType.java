package com.paystream.ledger.domain;

/** Why money moved. SETTLEMENT comes with payouts (P9-11); REVERSAL with the first correction. */
public enum EntryType {
    PAYMENT_CAPTURE,
    /** The bank gave part or all of a capture back to the payer (Phase 9, P9-6). */
    PAYMENT_REFUND
}

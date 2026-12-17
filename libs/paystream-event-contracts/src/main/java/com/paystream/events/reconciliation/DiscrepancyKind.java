package com.paystream.events.reconciliation;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * What reconciliation found wrong (Phase 9 design §2.9). Open: a later phase may add kinds; a value
 * this build doesn't know reads as {@link #UNKNOWN}. Producers never write {@code UNKNOWN}.
 */
public enum DiscrepancyKind {
    /** We say it succeeded; the bank's files for D and D+1 don't list it (money we think moved). */
    MISSING_AT_BANK,
    /** The bank says it succeeded; we have no record of it, or a final non-success. */
    MISSING_AT_US,
    /** Succeeded at the bank and for us, but the books have no entry (unbooked money). */
    MISSING_IN_LEDGER,
    /** Both sides have the operation, with different amounts. */
    AMOUNT_MISMATCH,
    @JsonEnumDefaultValue
    UNKNOWN
}

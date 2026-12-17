package com.paystream.events.reconciliation;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/** The bank's final word on one operation, from its activity files (Phase 9 design §2.11). */
public enum ResolvedOutcome {
    /** The bank did it (approved, captured, voided, refunded). */
    SUCCEEDED,
    /** The bank refused it. */
    DECLINED,
    /** In neither the file for its day nor the next: the bank never processed it. */
    NOT_PROCESSED,
    /** A newer producer's word: a reader must not guess, it waits for a build that knows it. */
    @JsonEnumDefaultValue
    UNKNOWN
}

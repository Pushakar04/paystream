package com.paystream.events.ledger;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * Why money moved, as published. Open: a value this build doesn't know reads as {@link #UNKNOWN}
 * (Phase 5 §2.6 reader rule 2), so Phase 9 can add {@code REFUND} and {@code SETTLEMENT} without
 * breaking older consumers. Producers never write {@code UNKNOWN}.
 */
public enum LedgerEntryType {
    PAYMENT_CAPTURE,
    @JsonEnumDefaultValue
    UNKNOWN
}

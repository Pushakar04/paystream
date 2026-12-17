package com.paystream.events.ledger;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * Why money moved, as published. Open: a value this build doesn't know reads as {@link #UNKNOWN}
 * (Phase 5 §2.6 reader rule 2), so a later phase can add {@code SETTLEMENT} without breaking older
 * consumers. Producers never write {@code UNKNOWN}.
 */
public enum LedgerEntryType {
    PAYMENT_CAPTURE,
    /** Phase 9b (revision r2): a refund; {@code refund_id} names it. */
    PAYMENT_REFUND,
    @JsonEnumDefaultValue
    UNKNOWN
}

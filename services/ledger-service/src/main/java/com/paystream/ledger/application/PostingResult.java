package com.paystream.ledger.application;

/** What posting an entry did. */
public enum PostingResult {
    /** The entry, its lines and the balances it moves were written. */
    POSTED,
    /** The same business fact was already booked: nothing was written (design §2.11). */
    DUPLICATE
}

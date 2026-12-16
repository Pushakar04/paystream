package com.paystream.ledger.domain;

/**
 * A rule of the books was broken: an entry that doesn't balance, a zero amount, mixed currencies.
 * Always a bug in the caller, never a transient condition: retrying produces the same entry, so a
 * consumer sends the message to its dead-letter topic (design §2.12, F8-d).
 */
public class LedgerViolation extends IllegalArgumentException {

    public LedgerViolation(String message) {
        super(message);
    }
}

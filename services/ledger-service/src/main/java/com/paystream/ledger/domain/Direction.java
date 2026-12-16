package com.paystream.ledger.domain;

/** The side of a ledger line. A debit puts value into an account, a credit takes it out of one. */
public enum Direction {
    DEBIT,
    CREDIT;

    public Direction opposite() {
        return this == DEBIT ? CREDIT : DEBIT;
    }
}

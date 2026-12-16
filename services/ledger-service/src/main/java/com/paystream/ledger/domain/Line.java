package com.paystream.ledger.domain;

import java.util.Objects;

/**
 * One line of a journal entry: an amount on one side of one account. The amount is always positive;
 * the direction carries the sign (blueprint §8.3 rule 2).
 */
public record Line(AccountKey account, Direction direction, long amount) {

    public Line {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(direction, "direction");
        if (amount <= 0) {
            throw new LedgerViolation(
                    "a line's amount must be > 0, was " + amount + " on " + account);
        }
    }

    public static Line debit(AccountKey account, long amount) {
        return new Line(account, Direction.DEBIT, amount);
    }

    public static Line credit(AccountKey account, long amount) {
        return new Line(account, Direction.CREDIT, amount);
    }

    /** This line's effect on its account's balance, in the account's normal direction. */
    public long balanceEffect() {
        return account.type().signed(direction, amount);
    }
}

package com.paystream.ledger.application;

/**
 * The business fact was already booked, <b>with different numbers</b>: the same capture with
 * another amount, currency, mode or merchant. That is not a replay to ignore; one of the two
 * messages is wrong and a person must look. Not transient: the consumer dead-letters it (P1).
 */
public class ConflictingFactException extends RuntimeException {

    public ConflictingFactException(String message) {
        super(message);
    }
}

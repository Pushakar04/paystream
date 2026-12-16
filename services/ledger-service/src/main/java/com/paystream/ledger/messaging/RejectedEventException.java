package com.paystream.ledger.messaging;

/** A payment event the ledger can't book as it is: never transient, dead-lettered at once. */
public class RejectedEventException extends RuntimeException {

    public RejectedEventException(String message) {
        super(message);
    }
}

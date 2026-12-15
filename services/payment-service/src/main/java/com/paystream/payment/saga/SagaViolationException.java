package com.paystream.payment.saga;

/**
 * A reply that answers the current command but can't be right: another operation's id, a reply type
 * that doesn't fit the step. A bug somewhere: never guessed around, the reply is dead-lettered.
 */
public class SagaViolationException extends RuntimeException {

    public SagaViolationException(String message) {
        super(message);
    }
}

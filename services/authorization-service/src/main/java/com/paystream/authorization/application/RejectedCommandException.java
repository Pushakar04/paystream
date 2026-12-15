package com.paystream.authorization.application;

/**
 * A command this service must not act on: undecodable, a type it doesn't handle, or a request id
 * reused for a different operation. Never retried: it goes to the dead-letter topic (P7-8), and the
 * saga waiting for it becomes overdue (§2.4).
 */
public class RejectedCommandException extends RuntimeException {

    public RejectedCommandException(String message) {
        super(message);
    }
}

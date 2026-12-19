package com.paystream.reporting.messaging;

/** An event reporting can't apply as it is: never transient, dead-lettered at once. */
public class RejectedEventException extends RuntimeException {

    public RejectedEventException(String message) {
        super(message);
    }
}

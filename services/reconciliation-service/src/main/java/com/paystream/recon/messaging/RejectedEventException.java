package com.paystream.recon.messaging;

/** An event reconciliation can't read as it is: never transient, dead-lettered at once. */
public class RejectedEventException extends RuntimeException {

    public RejectedEventException(String message) {
        super(message);
    }
}

package com.paystream.notification.messaging;

/** A payment event that can't become a webhook as it is: never transient, dead-lettered at once. */
public class RejectedEventException extends RuntimeException {

    public RejectedEventException(String message) {
        super(message);
    }
}

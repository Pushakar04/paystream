package com.paystream.reporting.projection;

/**
 * A consumed event carries a value this build can't place (an open enum read as {@code UNKNOWN}: a
 * newer producer). Never transient: the consumer dead-letters it, to replay after an upgrade.
 */
public class UnprojectableEventException extends RuntimeException {

    public UnprojectableEventException(String message) {
        super(message);
    }
}

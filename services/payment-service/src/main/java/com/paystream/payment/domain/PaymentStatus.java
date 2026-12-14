package com.paystream.payment.domain;

/** Payment lifecycle states (blueprint §11.1). Stored by name: never rename a constant. */
public enum PaymentStatus {
    CREATED,
    AUTHORIZATION_PENDING,
    AUTHORIZED,
    DECLINED,
    OUTCOME_UNKNOWN,
    FAILED,
    CAPTURE_PENDING,
    CAPTURED,
    CAPTURE_UNKNOWN,
    PARTIALLY_REFUNDED,
    REFUNDED,
    CANCELLED,
    EXPIRED;

    /** No transition leaves a terminal state; late or duplicate events are absorbed. */
    public boolean isTerminal() {
        return PaymentStateMachine.allowedFrom(this).isEmpty();
    }
}

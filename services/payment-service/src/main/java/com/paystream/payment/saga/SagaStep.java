package com.paystream.payment.saga;

/** Design §2.2. Stored by name: never rename a constant. */
public enum SagaStep {
    AUTHORIZE,
    CAPTURE,
    VOID,
    /** Asking the acquirer what happened to an operation whose outcome is unknown. */
    INQUIRE,
    WAITING,
    DONE
}

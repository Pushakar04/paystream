package com.paystream.payment.domain;

/**
 * A refund's outcome (design §2.3, P9-5). PENDING until the bank answers; the public API shows the
 * same three values. How a pending refund is being processed (sent, awaiting, inquiring, stuck) is
 * processing state, added with the processor in 9b, not a status the merchant sees.
 */
public enum RefundStatus {
    PENDING,
    SUCCEEDED,
    FAILED;

    public boolean isFinal() {
        return this != PENDING;
    }
}

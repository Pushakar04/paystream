package com.paystream.payment.saga;

/** Stored by name: never rename a constant. */
public enum SagaStatus {
    /** A command is in flight, or the next one is scheduled. */
    RUNNING,
    /** Nothing to do until the merchant acts (manual capture, Phase 7d). */
    WAITING,
    COMPLETED,
    /** Gave up acting on its own (inquiry budget spent, void refused): a person resolves it. */
    STUCK
}

package com.paystream.payment.saga;

import java.util.List;

/**
 * What the saga decided about one reply or one due alarm: payment transitions in order, and at most
 * one command to send. The {@link SagaInstance} itself was already changed in memory.
 */
public record Decision(
        Verdict verdict,
        List<PaymentChange> changes,
        SagaCommand command,
        Discrepancy discrepancy) {

    public enum Verdict {
        APPLIED,
        /** A reply to a command the saga no longer waits for (§2.8): acknowledged, ignored. */
        STALE,
        /**
         * The acquirer reports money held or moved on a payment Paystream already ended (§2.6,
         * §2.8): counted and logged; a hold is voided ({@link #command()}), a capture can't be.
         */
        DISCREPANCY
    }

    /** Kinds of {@link Verdict#DISCREPANCY}, the {@code kind} tag of the metric. */
    public enum Discrepancy {
        /** An approval for a DECLINED/FAILED payment: the payer has a hold we don't want. */
        LATE_AUTHORIZATION,
        /** A capture success for a payment that didn't capture: money moved (Phase 9 refunds). */
        LATE_CAPTURE
    }

    public Decision {
        changes = List.copyOf(changes);
    }

    static Decision stale() {
        return new Decision(Verdict.STALE, List.of(), null, null);
    }

    static Decision applied(List<PaymentChange> changes, SagaCommand command) {
        return new Decision(Verdict.APPLIED, changes, command, null);
    }

    static Decision discrepancy(Discrepancy kind, SagaCommand command) {
        return new Decision(Verdict.DISCREPANCY, List.of(), command, kind);
    }
}

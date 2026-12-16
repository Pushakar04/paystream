package com.paystream.payment.saga;

import java.util.List;

/**
 * What the saga decided about one reply or one due alarm: payment transitions in order, and at most
 * one command to send. The {@link SagaInstance} itself was already changed in memory.
 */
public record Decision(Verdict verdict, List<PaymentChange> changes, SagaCommand command) {

    public enum Verdict {
        APPLIED,
        /** A reply to a command the saga no longer waits for (§2.8): acknowledged, ignored. */
        STALE
    }

    public Decision {
        changes = List.copyOf(changes);
    }

    static Decision stale() {
        return new Decision(Verdict.STALE, List.of(), null);
    }

    static Decision applied(List<PaymentChange> changes, SagaCommand command) {
        return new Decision(Verdict.APPLIED, changes, command);
    }
}

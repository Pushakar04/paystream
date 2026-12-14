package com.paystream.payment.domain;

import static com.paystream.payment.domain.PaymentStatus.AUTHORIZATION_PENDING;
import static com.paystream.payment.domain.PaymentStatus.AUTHORIZED;
import static com.paystream.payment.domain.PaymentStatus.CANCELLED;
import static com.paystream.payment.domain.PaymentStatus.CAPTURED;
import static com.paystream.payment.domain.PaymentStatus.CAPTURE_PENDING;
import static com.paystream.payment.domain.PaymentStatus.CAPTURE_UNKNOWN;
import static com.paystream.payment.domain.PaymentStatus.CREATED;
import static com.paystream.payment.domain.PaymentStatus.DECLINED;
import static com.paystream.payment.domain.PaymentStatus.EXPIRED;
import static com.paystream.payment.domain.PaymentStatus.FAILED;
import static com.paystream.payment.domain.PaymentStatus.OUTCOME_UNKNOWN;
import static com.paystream.payment.domain.PaymentStatus.PARTIALLY_REFUNDED;
import static com.paystream.payment.domain.PaymentStatus.REFUNDED;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * The only place payment transitions are defined (blueprint §11.1): the state machine as data, not
 * as {@code if}s scattered across services. {@link Payment} asks it before every status change;
 * {@code PaymentStateMachineTest} checks all 13 x 13 pairs against the design.
 *
 * <p>Phase 3 reaches only {@code CREATED -> CANCELLED | EXPIRED}. The rest is the contract later
 * phases build on (authorization, capture, refunds).
 */
public final class PaymentStateMachine {

    private static final Map<PaymentStatus, Set<PaymentStatus>> TRANSITIONS;

    static {
        Map<PaymentStatus, Set<PaymentStatus>> t = new EnumMap<>(PaymentStatus.class);
        for (PaymentStatus s : PaymentStatus.values()) {
            t.put(s, EnumSet.noneOf(PaymentStatus.class));
        }
        t.get(CREATED).addAll(EnumSet.of(AUTHORIZATION_PENDING, CANCELLED, EXPIRED));
        t.get(AUTHORIZATION_PENDING)
                .addAll(EnumSet.of(AUTHORIZED, DECLINED, OUTCOME_UNKNOWN, FAILED));
        t.get(OUTCOME_UNKNOWN).addAll(EnumSet.of(AUTHORIZED, DECLINED));
        t.get(AUTHORIZED).addAll(EnumSet.of(CAPTURE_PENDING, CANCELLED, EXPIRED));
        t.get(CAPTURE_PENDING).addAll(EnumSet.of(CAPTURED, AUTHORIZED, CAPTURE_UNKNOWN));
        t.get(CAPTURE_UNKNOWN).addAll(EnumSet.of(CAPTURED, AUTHORIZED));
        t.get(CAPTURED).addAll(EnumSet.of(PARTIALLY_REFUNDED, REFUNDED));
        t.get(PARTIALLY_REFUNDED).addAll(EnumSet.of(PARTIALLY_REFUNDED, REFUNDED));
        // DECLINED, FAILED, CANCELLED, EXPIRED, REFUNDED: terminal (no outgoing transitions)
        t.replaceAll((from, to) -> Collections.unmodifiableSet(to));
        TRANSITIONS = Collections.unmodifiableMap(t);
    }

    private PaymentStateMachine() {}

    public static boolean canTransition(PaymentStatus from, PaymentStatus to) {
        return TRANSITIONS.get(from).contains(to);
    }

    public static Set<PaymentStatus> allowedFrom(PaymentStatus from) {
        return TRANSITIONS.get(from);
    }
}

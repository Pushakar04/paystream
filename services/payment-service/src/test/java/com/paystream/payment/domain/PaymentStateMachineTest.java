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
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Phase 3 exit criterion: every legal AND every illegal transition. The expected set is written out
 * here independently of the production table (copied from blueprint §11.1), so a change to either
 * one fails this test.
 */
class PaymentStateMachineTest {

    record Edge(PaymentStatus from, PaymentStatus to) {}

    private static final Set<Edge> LEGAL =
            Set.of(
                    new Edge(CREATED, AUTHORIZATION_PENDING),
                    new Edge(CREATED, CANCELLED),
                    new Edge(CREATED, EXPIRED),
                    new Edge(AUTHORIZATION_PENDING, AUTHORIZED),
                    new Edge(AUTHORIZATION_PENDING, DECLINED),
                    new Edge(AUTHORIZATION_PENDING, OUTCOME_UNKNOWN),
                    new Edge(AUTHORIZATION_PENDING, FAILED),
                    new Edge(OUTCOME_UNKNOWN, AUTHORIZED),
                    new Edge(OUTCOME_UNKNOWN, DECLINED),
                    new Edge(AUTHORIZED, CAPTURE_PENDING),
                    new Edge(AUTHORIZED, CANCELLED),
                    new Edge(AUTHORIZED, EXPIRED),
                    new Edge(CAPTURE_PENDING, CAPTURED),
                    new Edge(CAPTURE_PENDING, AUTHORIZED),
                    new Edge(CAPTURE_PENDING, CAPTURE_UNKNOWN),
                    new Edge(CAPTURE_UNKNOWN, CAPTURED),
                    new Edge(CAPTURE_UNKNOWN, AUTHORIZED),
                    new Edge(CAPTURED, PARTIALLY_REFUNDED),
                    new Edge(CAPTURED, REFUNDED),
                    new Edge(PARTIALLY_REFUNDED, PARTIALLY_REFUNDED),
                    new Edge(PARTIALLY_REFUNDED, REFUNDED));

    static Stream<Arguments> everyPair() {
        return Arrays.stream(PaymentStatus.values())
                .flatMap(from ->
                        Arrays.stream(PaymentStatus.values()).map(to -> Arguments.of(from, to)));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("everyPair")
    void transitionIsLegalExactlyWhenTheDesignSaysSo(PaymentStatus from, PaymentStatus to) {
        assertThat(PaymentStateMachine.canTransition(from, to))
                .isEqualTo(LEGAL.contains(new Edge(from, to)));
    }

    @Test
    void coversAll169PairsAnd21LegalOnes() {
        assertThat(everyPair()).hasSize(13 * 13);
        assertThat(LEGAL).hasSize(21);
    }

    @Test
    void terminalStatesHaveNoWayOut() {
        assertThat(EnumSet.allOf(PaymentStatus.class).stream().filter(PaymentStatus::isTerminal))
                .containsExactlyInAnyOrderElementsOf(
                        List.of(DECLINED, FAILED, CANCELLED, EXPIRED, REFUNDED));
    }

    @Test
    void everyStatusIsReachableFromCreated() {
        Set<PaymentStatus> seen = EnumSet.of(CREATED);
        boolean grew = true;
        while (grew) {
            Set<PaymentStatus> next = EnumSet.copyOf(seen);
            seen.forEach(s -> next.addAll(PaymentStateMachine.allowedFrom(s)));
            grew = next.size() > seen.size();
            seen = next;
        }
        assertThat(seen).isEqualTo(EnumSet.allOf(PaymentStatus.class));
    }
}

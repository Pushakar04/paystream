package com.paystream.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.LongRange;

/**
 * Exit criterion 1 of Phase 9, at the domain level: <b>whatever happens to a payment's refunds, the
 * refunded and reserved amounts never exceed what was captured</b> (design §2.2).
 *
 * <p>jqwik generates random histories of operations (request a refund of some amount or of
 * "everything left", the bank approves or refuses a pending one) and checks the payment against a
 * simple model after every step. A failing history is shrunk to the shortest one that still fails.
 * The concurrency half of the criterion (two requests at once) is {@code RefundApiIT}: the domain
 * can only be right for requests that see each other's reservations, which the row lock ensures.
 */
class RefundPropertyTest {

    private static final Instant T0 = Instant.parse("2026-12-20T10:00:00Z");

    /** One step: refund (amount null = everything left), or the bank answers pending #index. */
    sealed interface Op {}

    record Request(Long amount) implements Op {}

    record BankApproves(int index) implements Op {}

    record BankRefuses(int index) implements Op {}

    @Provide
    Arbitrary<List<Op>> histories() {
        Arbitrary<Op> request =
                Arbitraries.longs()
                        .between(-5, 140_000)
                        .injectNull(0.15)
                        .map(a -> (Op) new Request(a));
        Arbitrary<Op> approve = Arbitraries.integers().between(0, 20).map(BankApproves::new);
        Arbitrary<Op> refuse = Arbitraries.integers().between(0, 20).map(BankRefuses::new);
        return Arbitraries.frequencyOf(
                        net.jqwik.api.Tuple.of(5, request),
                        net.jqwik.api.Tuple.of(3, approve),
                        net.jqwik.api.Tuple.of(2, refuse))
                .list()
                .ofMaxSize(60);
    }

    @Property
    void refundsNeverExceedTheCapturedAmount(
            @ForAll("histories") List<Op> history,
            @ForAll @LongRange(min = 1, max = 125_000) long captured) {
        Payment p = captured(captured);
        List<Refund> pending = new ArrayList<>();
        long refunded = 0;
        int created = 0;
        Instant now = T0;

        for (Op op : history) {
            now = now.plusSeconds(1);
            switch (op) {
                case Request(Long amount) -> {
                    long reserved = pending.stream().mapToLong(r -> r.amount().minorUnits()).sum();
                    long available = captured - refunded - reserved;
                    long wanted = amount == null ? available : amount;
                    if (refunded == captured) {
                        assertRefused(p, amount, now, ErrorCode.REFUND_NOT_ALLOWED);
                    } else if (wanted <= 0 || wanted > available) {
                        assertRefused(p, amount, now, ErrorCode.REFUND_EXCEEDS_AVAILABLE);
                    } else {
                        Refund r = p.reserveRefund(amount, null, null, now);
                        created++;
                        assertThat(r.amount().minorUnits()).isEqualTo(wanted);
                        assertThat(r.getSequence()).isEqualTo(created);
                        assertThat(r.getStatus()).isEqualTo(RefundStatus.PENDING);
                        pending.add(r);
                    }
                }
                case BankApproves(int index) -> {
                    if (!pending.isEmpty()) {
                        Refund r = pending.remove(index % pending.size());
                        p.refundSucceeded(r, now, UUID.randomUUID());
                        refunded += r.amount().minorUnits();
                        assertThat(r.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
                    }
                }
                case BankRefuses(int index) -> {
                    if (!pending.isEmpty()) {
                        Refund r = pending.remove(index % pending.size());
                        p.refundFailed(r, "refund_declined", now);
                        assertThat(r.getStatus()).isEqualTo(RefundStatus.FAILED);
                    }
                }
            }

            long reserved = pending.stream().mapToLong(r -> r.amount().minorUnits()).sum();
            assertThat(p.amountRefunded().minorUnits()).isEqualTo(refunded);
            assertThat(p.amountRefundPending().minorUnits()).isEqualTo(reserved);
            assertThat(refunded + reserved).isLessThanOrEqualTo(captured); // the exit criterion
            assertThat(p.amountRefundable().minorUnits()).isEqualTo(captured - refunded - reserved);
            assertThat(p.getRefundCount()).isEqualTo(created);
            assertThat(p.getStatus())
                    .isEqualTo(
                            refunded == 0
                                    ? PaymentStatus.CAPTURED
                                    : refunded == captured
                                            ? PaymentStatus.REFUNDED
                                            : PaymentStatus.PARTIALLY_REFUNDED);
        }
    }

    /** A refused request changes nothing. */
    private static void assertRefused(Payment p, Long amount, Instant now, ErrorCode code) {
        long pendingBefore = p.amountRefundPending().minorUnits();
        int countBefore = p.getRefundCount();
        assertThatThrownBy(() -> p.reserveRefund(amount, null, null, now))
                .isInstanceOfSatisfying(
                        PaystreamException.class, e -> assertThat(e.errorCode()).isEqualTo(code));
        assertThat(p.amountRefundPending().minorUnits()).isEqualTo(pendingBefore);
        assertThat(p.getRefundCount()).isEqualTo(countBefore);
    }

    static Payment captured(long amount) {
        Payment p =
                Payment.create(
                        UUID.randomUUID(),
                        false,
                        new Payment.Details(
                                Money.of(125_000, Currency.INR),
                                CaptureMethod.AUTOMATIC,
                                "card",
                                "tok_visa",
                                null,
                                null,
                                null,
                                null),
                        Actor.apiKey(UUID.randomUUID()),
                        T0,
                        Duration.ofMinutes(30));
        p.confirm(Actor.apiKey(UUID.randomUUID()), T0);
        p.authorized(
                new Payment.Authorization(125_000, Currency.INR, "A1B2C3", "acq_1", "VISA", "4242"),
                T0,
                Duration.ofDays(7),
                UUID.randomUUID());
        p.capturePending(amount, T0, UUID.randomUUID());
        p.captured(amount, Currency.INR, T0, UUID.randomUUID());
        return p;
    }
}

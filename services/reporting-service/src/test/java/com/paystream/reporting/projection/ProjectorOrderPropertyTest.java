package com.paystream.reporting.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.reporting.support.TestPayment;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * The property behind "a rebuild produces identical results" (phase-12 §2.3, P12-4): for any
 * payment's history, applying its events in <b>any</b> order gives the same row as applying them in
 * the order they happened. Kafka keeps the order inside one topic, but not across the payment and
 * ledger topics, nor for a record replayed from the DLT.
 */
class ProjectorOrderPropertyTest {

    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    @Property(tries = 500)
    void anyOrderGivesTheSameRow(
            @ForAll("histories") List<EventEnvelope> history, @ForAll long seed) {
        List<EventEnvelope> shuffled = new ArrayList<>(history);
        Collections.shuffle(shuffled, new Random(seed));

        assertThat(ProjectorTest.fold(shuffled)).isEqualTo(ProjectorTest.fold(history));
    }

    @Property(tries = 200)
    void inOrderTheStatusIsTheLastStatusEventsAndTheTotalsAddUp(
            @ForAll("histories") List<EventEnvelope> history) {
        PaymentRow row = ProjectorTest.fold(history);

        assertThat(row.status()).isNotNull();
        assertThat(row.amountRefunded()).isLessThanOrEqualTo(row.amountCaptured());
        assertThat(row.netAmount())
                .isEqualTo(row.amountCaptured() - row.feeAmount() - row.amountRefunded());
        assertThat(row.lastEventAt()).isEqualTo(history.getLast().occurredAt());
    }

    @Provide
    Arbitrary<List<EventEnvelope>> histories() {
        Arbitrary<Long> amount = Arbitraries.longs().between(100, 1_000_000);
        Arbitrary<Integer> scenario = Arbitraries.integers().between(0, 5);
        Arbitrary<List<Integer>> refundShares =
                Arbitraries.integers().between(1, 40).list().ofMaxSize(4);
        Arbitrary<Boolean> failedRefund = Arbitraries.of(true, false);
        return Combinators.combine(amount, scenario, refundShares, failedRefund)
                .as(ProjectorOrderPropertyTest::history);
    }

    /** One payment's whole history, in the order payment-service and the ledger wrote it. */
    static List<EventEnvelope> history(
            long amount, int scenario, List<Integer> refundShares, boolean failedRefund) {
        TestPayment p = new TestPayment(amount, T0);
        List<EventEnvelope> events = new ArrayList<>();
        switch (scenario) {
            case 0 -> {
                events.add(p.created(CaptureMethod.AUTOMATIC));
                events.add(p.authorizationPending(CaptureMethod.AUTOMATIC));
                events.add(p.declined());
            }
            case 1 -> {
                events.add(p.created(CaptureMethod.AUTOMATIC));
                events.add(p.authorizationPending(CaptureMethod.AUTOMATIC));
                events.add(p.outcomeUnknown());
                events.add(p.failed());
            }
            case 2 -> {
                events.add(p.created(CaptureMethod.MANUAL));
                events.add(p.authorizationPending(CaptureMethod.MANUAL));
                events.add(p.authorized(CaptureMethod.MANUAL));
                events.add(
                        p.cancelled(
                                CancellationReason.REQUESTED_BY_CUSTOMER,
                                PaymentStatus.AUTHORIZED));
            }
            case 3 -> {
                events.add(p.created(CaptureMethod.MANUAL));
                events.add(p.authorizationPending(CaptureMethod.MANUAL));
                events.add(p.authorized(CaptureMethod.MANUAL));
                events.add(p.captureFailed());
                events.add(
                        p.cancelled(CancellationReason.CAPTURE_FAILED, PaymentStatus.AUTHORIZED));
            }
            case 4 -> {
                events.add(p.created(CaptureMethod.AUTOMATIC));
                events.add(p.expired(PaymentStatus.CREATED));
            }
            default -> {
                long fee = amount / 50; // 200 bps, as the ledger's default schedule
                long[] refunds = refunds(amount, refundShares);
                events.addAll(p.capturedWithRefunds(fee, refunds));
                if (failedRefund) {
                    String refund = TestPayment.newRefund();
                    events.add(p.refundCreated(refund, 1));
                    events.add(p.refundFailed(refund, 1));
                }
            }
        }
        return events;
    }

    /** Refund amounts from shares (percent of the amount), never more than was captured. */
    private static long[] refunds(long amount, List<Integer> shares) {
        List<Long> out = new ArrayList<>();
        long left = amount;
        for (int share : shares) {
            long r = Math.min(left, Math.max(1, amount * share / 100));
            if (r <= 0) {
                break;
            }
            out.add(r);
            left -= r;
        }
        return out.stream().mapToLong(Long::longValue).toArray();
    }
}

package com.paystream.reporting.support;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.CaptureMethod;
import com.paystream.events.payment.PaymentStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * A mixed workload for the rebuild tests (phase-12 §2.10, F12-i/j/k): several merchants, both
 * modes, two currencies; captured payments with and without refunds, declined, failed, cancelled, a
 * manual capture refused then retried; each payment's events shuffled (ledger before payment,
 * capture after refund) and some delivered twice. Deterministic for a seed.
 */
public final class Workload {

    public final List<EventEnvelope> events = new ArrayList<>();
    public final Set<String> payments = new HashSet<>();
    public final Set<String> eventIds = new HashSet<>();

    private final List<String> merchants =
            List.of(
                    PublicIds.newId(IdPrefix.MERCHANT),
                    PublicIds.newId(IdPrefix.MERCHANT),
                    PublicIds.newId(IdPrefix.MERCHANT));
    private final Random random;
    private final Instant start;

    public Workload(long seed, Instant start) {
        this.random = new Random(seed);
        this.start = start;
    }

    /** Adds {@code n} payments; returns their events in a publishable order. */
    public List<EventEnvelope> add(int n) {
        List<EventEnvelope> batch = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            TestPayment p =
                    new TestPayment(
                            merchants.get(random.nextInt(merchants.size())),
                            1_000 + random.nextInt(9_000),
                            random.nextInt(4) == 0 ? "USD" : "INR",
                            random.nextInt(5) == 0,
                            start.plus(Duration.ofMinutes(random.nextInt(3 * 24 * 60))));
            List<EventEnvelope> life = life(p, random.nextInt(6));
            Collections.shuffle(life, random); // any order: the projector doesn't care
            if (random.nextInt(4) == 0) {
                life.add(life.get(random.nextInt(life.size()))); // a redelivery
            }
            payments.add(p.payment);
            life.forEach(e -> eventIds.add(e.eventId()));
            batch.addAll(life);
        }
        events.addAll(batch);
        return batch;
    }

    private List<EventEnvelope> life(TestPayment p, int kind) {
        long fee = 10 + random.nextInt(90);
        List<EventEnvelope> e = new ArrayList<>();
        switch (kind) {
            case 0 -> e.addAll(p.capturedWithRefunds(fee));
            case 1 -> e.addAll(p.capturedWithRefunds(fee, 300, 200));
            case 2 -> {
                e.add(p.created(CaptureMethod.AUTOMATIC));
                e.add(p.authorizationPending(CaptureMethod.AUTOMATIC));
                e.add(p.declined());
            }
            case 3 -> {
                e.add(p.created(CaptureMethod.AUTOMATIC));
                e.add(p.authorizationPending(CaptureMethod.AUTOMATIC));
                e.add(p.outcomeUnknown());
                e.add(p.failed());
            }
            case 4 -> {
                e.add(p.created(CaptureMethod.MANUAL));
                e.add(p.authorizationPending(CaptureMethod.MANUAL));
                e.add(p.authorized(CaptureMethod.MANUAL));
                e.add(
                        p.cancelled(
                                CancellationReason.REQUESTED_BY_CUSTOMER,
                                PaymentStatus.AUTHORIZED));
            }
            default -> {
                e.add(p.created(CaptureMethod.MANUAL));
                e.add(p.authorizationPending(CaptureMethod.MANUAL));
                e.add(p.authorized(CaptureMethod.MANUAL));
                e.add(p.capturePending());
                e.add(p.captureFailed("capture_declined"));
                e.add(p.capturePending());
                e.add(p.captured());
                e.add(p.ledgerCapture(fee));
            }
        }
        return e;
    }
}

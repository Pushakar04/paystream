package com.paystream.payment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.outbox.OutboxWriter;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.infrastructure.PaymentRepository;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.support.AbstractPaymentIT;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** Expiry, SKIP LOCKED and the cancel-vs-expiry race (Phase 3 design §2.4), on real MySQL. */
class ExpirySweeperIT extends AbstractPaymentIT {

    @Autowired ExpirySweeper sweeper;
    @Autowired PaymentRepository payments;
    @Autowired PaymentProperties properties;
    @Autowired TransactionTemplate tx;
    @Autowired Clock clock;
    @Autowired OutboxWriter outbox;
    @Autowired SagaService saga;

    @Test
    void onlyCreatedPaymentsPastTheirExpiryChange() {
        Merchant m = Merchant.random();
        String a = createdPaymentId(m);
        String cancelled = createdPaymentId(m);
        cancel(cancelled, m.testKey(), null);

        sweeper.expireDue(clock.instant().plus(Duration.ofMinutes(29)));
        assertThat(status(a)).isEqualTo("CREATED"); // not due yet

        sweeper.expireDue(clock.instant().plus(Duration.ofMinutes(31)));
        assertThat(status(a)).isEqualTo("EXPIRED");
        assertThat(status(cancelled)).isEqualTo("CANCELLED"); // terminal states are left alone
        assertThat(historyOf(paymentUuid(a))).containsExactly("CREATED", "EXPIRED");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT actor_type FROM payment_status_history"
                                        + " WHERE payment_id = ? AND to_status = 'EXPIRED'",
                                String.class,
                                bytes(paymentUuid(a))))
                .isEqualTo("SYSTEM");
    }

    /**
     * Two sweepers with small batches race over the same backlog. SKIP LOCKED makes them take
     * disjoint rows: every payment is expired exactly once (one EXPIRED history row each).
     */
    @Test
    void parallelSweepersExpireEachPaymentExactlyOnce() throws Exception {
        List<UUID> ids = new ArrayList<>();
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 60; i++) {
                Payment p = newPayment(now);
                payments.save(p);
                ids.add(p.getId());
            }
        });
        Instant later = now.plus(Duration.ofMinutes(31));
        ExpirySweeper small = smallBatchSweeper(5);

        AtomicInteger batchesA = new AtomicInteger();
        AtomicInteger batchesB = new AtomicInteger();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            Future<?> a = pool.submit(() -> drain(small, later, start, batchesA));
            Future<?> b = pool.submit(() -> drain(small, later, start, batchesB));
            start.countDown();
            a.get(60, TimeUnit.SECONDS);
            b.get(60, TimeUnit.SECONDS);
        }

        for (UUID id : ids) {
            assertThat(historyOf(id)).as(id.toString()).containsExactly("CREATED", "EXPIRED");
        }
        assertThat(batchesA.get() + batchesB.get()).isGreaterThanOrEqualTo(12); // 60 / 5
    }

    /**
     * The sweeper has claimed and expired a payment but not committed. A cancel arrives: its
     * unlocked read still sees CREATED (version 0), its write waits for the row lock, then matches
     * zero rows. The service re-reads and answers truthfully: 409, the payment is EXPIRED.
     */
    @Test
    void cancelRacingTheSweeperLosesSafely() throws Exception {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        Instant later = clock.instant().plus(Duration.ofMinutes(31));
        CountDownLatch expiredNotCommitted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<?> sweep =
                    pool.submit(() ->
                            tx.executeWithoutResult(s -> {
                                payments.claimExpired("CREATED", later, 1000)
                                        .forEach(p -> p.expire(later));
                                payments.flush(); // UPDATE sent, row locked
                                expiredNotCommitted.countDown();
                                await(commit);
                            }));
            assertThat(expiredNotCommitted.await(30, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Response> cancelling =
                    CompletableFuture.supplyAsync(() -> cancel(id, m.testKey(), null));
            Thread.sleep(500);
            assertThat(cancelling).as("cancel must wait for the sweeper's lock").isNotDone();

            commit.countDown();
            sweep.get(30, TimeUnit.SECONDS);
            Response r = cancelling.get(30, TimeUnit.SECONDS);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("INVALID_STATE_TRANSITION");
            assertThat(r.body().path("detail").asString()).contains("EXPIRED");
        }
        assertThat(status(id)).isEqualTo("EXPIRED");
        assertThat(historyOf(paymentUuid(id))).containsExactly("CREATED", "EXPIRED");
    }

    private void drain(ExpirySweeper s, Instant now, CountDownLatch start, AtomicInteger batches) {
        await(start);
        while (s.expireOneBatch(PaymentStatus.CREATED, now) > 0) {
            batches.incrementAndGet();
        }
    }

    private ExpirySweeper smallBatchSweeper(int batchSize) {
        PaymentProperties small =
                new PaymentProperties(
                        properties.currencies(),
                        properties.expireAfter(),
                        properties.maxRequestBody(),
                        new PaymentProperties.Sweeper(
                                true, Duration.ofSeconds(30), batchSize, 1000));
        return new ExpirySweeper(payments, tx, small, new SimpleMeterRegistry(), outbox, saga);
    }

    private Payment newPayment(Instant now) {
        return Payment.create(
                UUID.randomUUID(),
                false,
                new Payment.Details(
                        Money.of(100, Currency.INR),
                        CaptureMethod.AUTOMATIC,
                        "card",
                        "tok_success",
                        null,
                        null,
                        null,
                        null),
                Actor.apiKey(UUID.randomUUID()),
                now,
                Duration.ofMinutes(30));
    }

    private String status(String publicId) {
        return jdbc.queryForObject(
                "SELECT status FROM payments WHERE id = ?",
                String.class,
                bytes(paymentUuid(publicId)));
    }

    private List<String> historyOf(UUID id) {
        return jdbc.queryForList(
                "SELECT to_status FROM payment_status_history WHERE payment_id = ? ORDER BY id",
                String.class,
                bytes(id));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

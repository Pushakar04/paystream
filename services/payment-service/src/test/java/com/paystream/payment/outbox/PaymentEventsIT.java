package com.paystream.payment.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentCreatedV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.payment.application.ExpirySweeper;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.outbox.OutboxTable;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Phase 6 design §2.3: each payment change writes exactly its event, in the same transaction. */
class PaymentEventsIT extends AbstractPaymentIT {

    @Autowired ExpirySweeper sweeper;
    @Autowired Clock clock;

    private List<EventEnvelope> events(String paymentId) {
        return OutboxTable.events(jdbc, IdPrefix.PAYMENT, paymentId);
    }

    private int paymentVersion(String paymentId) {
        return jdbc.queryForObject(
                "SELECT version FROM payments WHERE id = ?",
                Integer.class,
                bytes(paymentUuid(paymentId)));
    }

    @Test
    void creatingAPaymentWritesPaymentCreated() {
        Merchant m = Merchant.random();

        Response r = createPayment(m.testKey(), paymentBody());

        String id = r.body().path("id").asString();
        List<EventEnvelope> events = events(id);
        assertThat(events).hasSize(1);
        EventEnvelope e = events.get(0);
        assertThat(e.type()).isEqualTo(EventType.PAYMENT_CREATED_V1);
        assertThat(e.aggregateId()).isEqualTo(id);
        assertThat(e.aggregateVersion()).isEqualTo(paymentVersion(id));
        assertThat(e.merchantId()).isEqualTo(m.id());
        assertThat(e.livemode()).isFalse();
        assertThat(e.producer()).isEqualTo("payment-service");
        assertThat(e.correlationId()).isEqualTo(r.header("X-Request-Id"));
        PaymentCreatedV1 data = (PaymentCreatedV1) e.data();
        assertThat(data.status()).isEqualTo(PaymentStatus.CREATED);
        assertThat(data.amount()).isEqualTo(125_000);
        assertThat(data.currency()).isEqualTo("INR");
        // events carry milliseconds (Phase 5 P5-4); the API shows microseconds
        assertThat(data.expiresAt())
                .isEqualTo(
                        java.time.Instant.parse(r.body().path("expires_at").asString())
                                .truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
    }

    @Test
    void aLiveModePaymentSaysSo() {
        Merchant m = Merchant.random();

        String id = createPayment(m.liveKey(), paymentBody()).body().path("id").asString();

        assertThat(events(id).get(0).livemode()).isTrue();
    }

    @Test
    void anIdempotentReplayWritesNoSecondEvent() {
        Merchant m = Merchant.random();
        String key = "idem-" + UUID.randomUUID();

        Response first = send("POST", "/v1/payments", m.testKey(), key, paymentBody());
        Response replay = send("POST", "/v1/payments", m.testKey(), key, paymentBody());

        assertThat(replay.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(events(first.body().path("id").asString())).hasSize(1);
    }

    @Test
    void aRejectedCreateWritesNothing() {
        Merchant m = Merchant.random();
        int before = OutboxTable.count(jdbc);

        Response r = createPayment(m.testKey(), with("currency", "XYZ"));

        assertThat(r.status()).isEqualTo(400);
        assertThat(OutboxTable.count(jdbc)).isEqualTo(before);
    }

    @Test
    void cancellingWritesPaymentCancelledWithTheNewVersion() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        Response r = cancel(id, m.testKey(), Map.of("cancellation_reason", "duplicate"));

        assertThat(r.status()).isEqualTo(200);
        List<EventEnvelope> events = events(id);
        assertThat(events)
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.PAYMENT_CREATED_V1, EventType.PAYMENT_CANCELLED_V1);
        EventEnvelope cancelled = events.get(1);
        assertThat(cancelled.aggregateVersion())
                .isEqualTo(paymentVersion(id))
                .isGreaterThan(events.get(0).aggregateVersion());
        assertThat(((PaymentCancelledV1) cancelled.data()).cancellationReason())
                .isEqualTo(CancellationReason.DUPLICATE);
        assertThat(((PaymentCancelledV1) cancelled.data()).previousStatus())
                .isEqualTo(PaymentStatus.CREATED); // r2 (Phase 7)
        assertThat(cancelled.correlationId()).isEqualTo(r.header("X-Request-Id"));
    }

    @Test
    void aFailedCancelWritesNothing() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        cancel(id, m.testKey(), Map.of("cancellation_reason", "duplicate"));

        Response again = cancel(id, m.testKey(), Map.of("cancellation_reason", "duplicate"));

        assertThat(again.status()).isEqualTo(409);
        assertThat(events(id)).hasSize(2);
    }

    @Test
    void theSweeperWritesPaymentExpiredWithoutACorrelationId() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        sweeper.expireDue(clock.instant().plus(Duration.ofDays(2)));

        List<EventEnvelope> events = events(id);
        assertThat(events)
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.PAYMENT_CREATED_V1, EventType.PAYMENT_EXPIRED_V1);
        EventEnvelope expired = events.get(1);
        assertThat(expired.correlationId()).isNull();
        assertThat(expired.aggregateVersion()).isEqualTo(paymentVersion(id));
        assertThat(((PaymentExpiredV1) expired.data()).status()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(((PaymentExpiredV1) expired.data()).previousStatus())
                .isEqualTo(PaymentStatus.CREATED); // r2 (Phase 7)
    }

    /**
     * Design §2.5: cancel and expire race on the same payments. Whatever wins, each payment ends
     * with exactly one terminal event, matching its final status and carrying its final version.
     */
    @Test
    void racingCancelAndExpireWriteExactlyOneTerminalEventPerPayment() throws Exception {
        Merchant m = Merchant.random();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add(createdPaymentId(m));
        }
        ExecutorService pool = Executors.newFixedThreadPool(ids.size() + 1);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        done.add(
                pool.submit(() -> {
                    start.await();
                    return sweeper.expireDue(clock.instant().plus(Duration.ofDays(2)));
                }));
        for (String id : ids) {
            done.add(
                    pool.submit(() -> {
                        start.await();
                        return cancel(id, m.testKey(), Map.of("cancellation_reason", "abandoned"))
                                .status();
                    }));
        }
        start.countDown();
        for (Future<?> f : done) {
            f.get();
        }
        pool.shutdown();
        sweeper.expireDue(clock.instant().plus(Duration.ofDays(2))); // any the race left behind

        for (String id : ids) {
            List<EventEnvelope> events = events(id);
            String status =
                    jdbc.queryForObject(
                            "SELECT status FROM payments WHERE id = ?",
                            String.class,
                            bytes(paymentUuid(id)));
            EventType expected =
                    status.equals("CANCELLED")
                            ? EventType.PAYMENT_CANCELLED_V1
                            : EventType.PAYMENT_EXPIRED_V1;
            assertThat(events)
                    .as(id)
                    .extracting(EventEnvelope::type)
                    .containsExactly(EventType.PAYMENT_CREATED_V1, expected);
            assertThat(events.get(1).aggregateVersion()).as(id).isEqualTo(paymentVersion(id));
        }
    }
}

package com.paystream.payment.saga;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.commands;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static com.paystream.payment.support.SagaFixtures.unknown;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.Via;
import com.paystream.payment.support.AbstractPaymentIT;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The scheduler (design §2.10): sends only what is delayed by design, once per due saga, on any
 * number of instances. Replies are handed to {@link SagaService} directly: Kafka is not the subject
 * here ({@code SagaFlowIT} covers it).
 */
class SagaSchedulerIT extends AbstractPaymentIT {

    @Autowired SagaService service;
    @Autowired SagaScheduler scheduler;
    @Autowired SagaRepository sagas;

    /** Confirmed, then the acquirer's outcome was unknown: an inquiry is due in 2 s. */
    private String inquiryDue() {
        Merchant m = Merchant.random();
        Response r = createPayment(m.testKey(), with("confirm", true));
        String id = r.body().path("id").asString();
        service.onReply(reply(lastCommand(jdbc, id), unknown(id, AcquirerOperation.AUTHORIZE)));
        return id;
    }

    @Test
    void twoInstancesActOnEachDueSagaExactlyOnce() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            ids.add(inquiryDue());
        }
        Instant later = Instant.now().plusSeconds(3);

        List<Integer> acted = inParallel(2, () -> scheduler.runDue(later));

        for (String id : ids) {
            assertThat(commands(jdbc, id))
                    .as(id)
                    .extracting(EventEnvelope::type)
                    .containsExactly(EventType.AUTHORIZE_PAYMENT_V1, EventType.INQUIRE_STATUS_V1);
        }
        assertThat(acted.stream().mapToInt(Integer::intValue).sum()).isGreaterThanOrEqualTo(20);
    }

    /** P7-3: a command whose reply is late is never resent, however late. */
    @Test
    void anOverdueCommandIsCountedNeverResent() {
        Merchant m = Merchant.random();
        String id = createPayment(m.testKey(), with("confirm", true)).body().path("id").asString();
        Instant anHourLater = Instant.now().plusSeconds(3600);

        scheduler.runDue(anHourLater);
        scheduler.refreshGauges(anHourLater);

        assertThat(commands(jdbc, id)).hasSize(1);
        assertThat(sagas.countOverdue(anHourLater)).isPositive();
        assertThat(meters.get("paystream.saga.overdue").gauge().value()).isPositive();
    }

    /** One broken saga must not block the others: it is pushed back a minute and counted. */
    @Test
    void aSagaThatFailsIsPushedBackAndTheOthersStillRun() {
        String broken = inquiryDue();
        String healthy = inquiryDue();
        // A state the saga can't act on (SEND in step AUTHORIZE: an authorize is never resent,
        // P7-3), due before the healthy one. (Since Phase 11, SEND in step CAPTURE is a retry.)
        jdbc.update(
                "UPDATE saga_instances SET current_step = 'AUTHORIZE', inquiry_operation = NULL,"
                        + " next_action_at = NOW(6) - INTERVAL 1 HOUR WHERE id = ?",
                bytes(paymentUuid(broken)));
        double failures = meters.counter("paystream.saga.scheduler.failures").count();
        // Whole microseconds: MySQL rounds (not truncates) the extra nanoseconds.
        Instant later =
                Instant.now().plusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.MICROS);

        scheduler.runDue(later);

        assertThat(commands(jdbc, healthy)).hasSize(2);
        assertThat(commands(jdbc, broken)).hasSize(1);
        assertThat(meters.counter("paystream.saga.scheduler.failures").count())
                .isEqualTo(failures + 1);
        Timestamp next =
                jdbc.queryForObject(
                        "SELECT next_action_at FROM saga_instances WHERE id = ?",
                        Timestamp.class,
                        bytes(paymentUuid(broken)));
        assertThat(next.toInstant()).isEqualTo(later.plus(SagaService.POISON_DELAY));
    }

    /**
     * Phase 11 (P11-4, F11-d payment side): the bank never received the capture. The payment stays
     * CAPTURE_PENDING, the scheduler sends capture:2 after the pause, and it captures: nobody
     * cancels, nothing is voided.
     */
    @Test
    void aCaptureTheBankNeverReceivedIsSentAgainAsCaptureTwo() {
        Merchant m = Merchant.random();
        String id = createPayment(m.testKey(), with("confirm", true)).body().path("id").asString();
        service.onReply(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        EventEnvelope first = lastCommand(jdbc, id);
        assertThat(((CapturePaymentV1) first.data()).acquirerRequestId())
                .isEqualTo(id + ":capture:1");
        double retries = meters.counter("paystream.saga.capture_retries").count();

        service.onReply(
                reply(
                        first,
                        new OperationFailedV1(
                                id,
                                AcquirerOperation.CAPTURE,
                                id + ":capture:1",
                                OperationFailureCode.ACQUIRER_UNREACHABLE)));

        assertThat(get("/v1/payments/" + id, m.testKey()).body().path("status").asString())
                .isEqualTo("CAPTURE_PENDING");
        assertThat(scheduler.runDue(Instant.now())).isZero(); // after the first pause (1 s)
        scheduler.runDue(Instant.now().plusSeconds(2));
        EventEnvelope second = lastCommand(jdbc, id);
        var c = (CapturePaymentV1) second.data();
        assertThat(c.acquirerRequestId()).isEqualTo(id + ":capture:2");
        assertThat(c.authorizationRequestId()).isEqualTo(id + ":authorize:1");
        assertThat(c.amount()).isEqualTo(125_000);
        assertThat(meters.counter("paystream.saga.capture_retries").count()).isEqualTo(retries + 1);

        service.onReply(
                reply(
                        second,
                        new CaptureSucceededV1(
                                id, id + ":capture:2", 125_000, "INR", "acq_capt_2", Via.REQUEST)));

        assertThat(get("/v1/payments/" + id, m.testKey()).body().path("status").asString())
                .isEqualTo("CAPTURED");
        assertThat(commands(jdbc, id))
                .extracting(EventEnvelope::type)
                .containsExactly(
                        EventType.AUTHORIZE_PAYMENT_V1,
                        EventType.CAPTURE_PAYMENT_V1,
                        EventType.CAPTURE_PAYMENT_V1); // no void
    }

    private static <T> List<T> inParallel(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(
                        pool.submit(() -> {
                            start.await();
                            return task.call();
                        }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}

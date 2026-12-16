package com.paystream.payment.saga;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.commands;
import static com.paystream.payment.support.SagaFixtures.key;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AuthorizationDeclinedV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.CaptureSucceededV1;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.authorization.VoidSucceededV1;
import com.paystream.events.payment.PaymentExpiredV1;
import com.paystream.payment.application.ExpirySweeper;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.outbox.OutboxTable;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PR 7d: what happens to an AUTHORIZED payment (design §2.6, §2.7, §5.1, P7-6, P7-11, P7-12). The
 * test plays authorization-service: it reads the saga's commands from the outbox and hands replies
 * to {@link SagaService#onReply} (the Kafka path is covered by {@code SagaFlowIT}).
 */
class AuthorizedLifecycleIT extends AbstractPaymentIT {

    @Autowired SagaService service;
    @Autowired ExpirySweeper sweeper;

    /** Confirmed MANUAL and approved by the bank: AUTHORIZED, the saga waits for the merchant. */
    private String authorizedManual(Merchant m) {
        Map<String, Object> body = with("capture_method", "MANUAL");
        body.put("confirm", true);
        String id = createPayment(m.testKey(), body).body().path("id").asString();
        service.onReply(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        assertThat(status(id)).isEqualTo("AUTHORIZED");
        return id;
    }

    private Response capture(String id, String passport, Object body) {
        return send(
                "POST",
                "/v1/payments/" + id + "/capture",
                passport,
                "cap-" + UUID.randomUUID(),
                body);
    }

    private String status(String id) {
        return jdbc.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, bytes(paymentUuid(id)));
    }

    private String saga(String id) {
        return jdbc.queryForObject(
                "SELECT CONCAT(status, ' ', current_step) FROM saga_instances WHERE id = ?",
                String.class,
                bytes(paymentUuid(id)));
    }

    private List<EventType> commandTypes(String id) {
        return commands(jdbc, id).stream().map(EventEnvelope::type).toList();
    }

    @Test
    void theMerchantCapturesPartOfAManualAuthorization() {
        Merchant m = Merchant.random();
        String id = authorizedManual(m);

        Response r = capture(id, m.testKey(), Map.of("amount", 100_000));

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.body().path("status").asString()).isEqualTo("CAPTURE_PENDING");
        EventEnvelope command = lastCommand(jdbc, id);
        var c = (CapturePaymentV1) command.data();
        assertThat(c.acquirerRequestId()).isEqualTo(key(id, AcquirerOperation.CAPTURE));
        assertThat(c.authorizationRequestId()).isEqualTo(key(id, AcquirerOperation.AUTHORIZE));
        assertThat(c.amount()).isEqualTo(100_000);
        assertThat(command.correlationId()).isEqualTo(r.header("X-Request-Id"));
        assertThat(saga(id)).isEqualTo("RUNNING CAPTURE");
        // the merchant's API key is the actor of the transition, not Paystream
        assertThat(
                        jdbc.queryForObject(
                                "SELECT actor_type FROM payment_status_history WHERE payment_id = ?"
                                        + " AND to_status = 'CAPTURE_PENDING'",
                                String.class,
                                bytes(paymentUuid(id))))
                .isEqualTo("API_KEY");

        service.onReply(
                reply(
                        command,
                        new CaptureSucceededV1(
                                id,
                                key(id, AcquirerOperation.CAPTURE),
                                100_000,
                                "INR",
                                "acq_capt_1",
                                Via.REQUEST)));

        Response after = get("/v1/payments/" + id, m.testKey());
        assertThat(after.body().path("status").asString()).isEqualTo("CAPTURED");
        assertThat(after.body().path("amount_captured").asLong()).isEqualTo(100_000);
        assertThat(saga(id)).isEqualTo("COMPLETED DONE");
    }

    @Test
    void captureWithoutAnAmountTakesEverythingAndAReplayedCaptureSendsOneCommand() {
        Merchant m = Merchant.random();
        String id = authorizedManual(m);
        String idem = "cap-" + UUID.randomUUID();

        Response first = send("POST", "/v1/payments/" + id + "/capture", m.testKey(), idem, null);
        Response again = send("POST", "/v1/payments/" + id + "/capture", m.testKey(), idem, null);

        assertThat(first.status()).isEqualTo(202);
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(commandTypes(id))
                .containsExactly(EventType.AUTHORIZE_PAYMENT_V1, EventType.CAPTURE_PAYMENT_V1);
        assertThat(((CapturePaymentV1) lastCommand(jdbc, id).data()).amount()).isEqualTo(125_000);
    }

    @Test
    void captureRulesOverHttp() {
        Merchant m = Merchant.random();
        String manual = authorizedManual(m);
        Map<String, Object> auto = paymentBody();
        auto.put("confirm", true);
        String automatic = createPayment(m.testKey(), auto).body().path("id").asString();

        assertThat(capture(automatic, m.testKey(), null).code()).isEqualTo("CAPTURE_NOT_ALLOWED");
        Response tooMuch = capture(manual, m.testKey(), Map.of("amount", 125_001));
        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.code()).isEqualTo("AMOUNT_EXCEEDS_CAPTURABLE");
        assertThat(capture(manual, m.testKey(), Map.of("amount", 0)).status()).isEqualTo(400);
        assertThat(capture(manual, m.testKey(), Map.of("amount", "1000")).status()).isEqualTo(400);
        Response noKey =
                send("POST", "/v1/payments/" + manual + "/capture", m.testKey(), null, null);
        assertThat(noKey.status()).isEqualTo(400);
        assertThat(capture(manual, Merchant.random().testKey(), null).status()).isEqualTo(404);

        jdbc.update(
                "UPDATE payments SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?",
                bytes(paymentUuid(manual)));
        Response expired = capture(manual, m.testKey(), null);
        assertThat(expired.status()).isEqualTo(422);
        assertThat(expired.code()).isEqualTo("PAYMENT_EXPIRED"); // even before the sweeper ran
        assertThat(status(manual)).isEqualTo("AUTHORIZED");
        assertThat(commandTypes(manual)).containsExactly(EventType.AUTHORIZE_PAYMENT_V1);
    }

    /** P7-6: CANCELLED at once, the void follows and is what completes the saga. */
    @Test
    void cancellingAnAuthorizedPaymentVoidsTheHold() {
        Merchant m = Merchant.random();
        String id = authorizedManual(m);

        Response r = cancel(id, m.testKey(), Map.of("cancellation_reason", "abandoned"));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("status").asString()).isEqualTo("CANCELLED");
        EventEnvelope command = lastCommand(jdbc, id);
        var v = (VoidAuthorizationV1) command.data();
        assertThat(v.acquirerRequestId()).isEqualTo(key(id, AcquirerOperation.VOID));
        assertThat(v.authorizationRequestId()).isEqualTo(key(id, AcquirerOperation.AUTHORIZE));
        assertThat(command.correlationId()).isEqualTo(r.header("X-Request-Id"));
        // payment.cancelled before the void, both in the cancel's transaction
        List<EventType> all =
                OutboxTable.events(jdbc, IdPrefix.PAYMENT, id).stream()
                        .map(EventEnvelope::type)
                        .toList();
        assertThat(all).endsWith(EventType.PAYMENT_CANCELLED_V1, EventType.VOID_AUTHORIZATION_V1);
        assertThat(saga(id)).isEqualTo("RUNNING VOID");

        service.onReply(
                reply(command, new VoidSucceededV1(id, v.acquirerRequestId(), Via.REQUEST)));

        assertThat(saga(id)).isEqualTo("COMPLETED DONE");
        assertThat(status(id)).isEqualTo("CANCELLED");
    }

    /** P7-11: the same sweeper, the same index; an expired authorization is voided too. */
    @Test
    void anAuthorizationNeverCapturedExpiresAndIsVoided() {
        Merchant m = Merchant.random();
        String id = authorizedManual(m);
        jdbc.update(
                "UPDATE payments SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?",
                bytes(paymentUuid(id)));

        assertThat(sweeper.expireDue(Instant.now())).isGreaterThanOrEqualTo(1);

        assertThat(status(id)).isEqualTo("EXPIRED");
        List<EventEnvelope> all = OutboxTable.events(jdbc, IdPrefix.PAYMENT, id);
        EventEnvelope expired =
                all.stream()
                        .filter(e -> e.type() == EventType.PAYMENT_EXPIRED_V1)
                        .findFirst()
                        .get();
        assertThat(((PaymentExpiredV1) expired.data()).previousStatus().name())
                .isEqualTo("AUTHORIZED");
        assertThat(all.getLast().type()).isEqualTo(EventType.VOID_AUTHORIZATION_V1);
        assertThat(all.getLast().correlationId()).isNull(); // no request: the sweeper
        assertThat(saga(id)).isEqualTo("RUNNING VOID");
    }

    /** F7-m: the bank approves a payment we declined. Paystream's answer stands; the hold goes. */
    @Test
    void aLateApprovalForADeclinedPaymentIsCountedAndVoided() {
        Merchant m = Merchant.random();
        Map<String, Object> body = paymentBody();
        body.put("confirm", true);
        String id = createPayment(m.testKey(), body).body().path("id").asString();
        EventEnvelope authorize = lastCommand(jdbc, id);
        service.onReply(
                reply(
                        authorize,
                        new AuthorizationDeclinedV1(
                                id,
                                key(id, AcquirerOperation.AUTHORIZE),
                                "do_not_honor",
                                Via.REQUEST)));
        assertThat(status(id)).isEqualTo("DECLINED");
        double before = discrepancies("late_authorization");

        // answers no current command: a stale approval, e.g. from a reconciliation
        EventEnvelope late =
                EventEnvelope.builder(approved(id, 125_000, Via.INQUIRY))
                        .aggregateVersion(authorize.aggregateVersion())
                        .merchantId(authorize.merchantId())
                        .livemode(false)
                        .occurredAt(Instant.now())
                        .producer("authorization-service")
                        .correlationId(null)
                        .causationId(PublicIds.newId(IdPrefix.EVENT))
                        .build();
        service.onReply(late);

        assertThat(discrepancies("late_authorization")).isEqualTo(before + 1);
        assertThat(status(id)).isEqualTo("DECLINED");
        assertThat(lastCommand(jdbc, id).type()).isEqualTo(EventType.VOID_AUTHORIZATION_V1);
        assertThat(saga(id)).isEqualTo("RUNNING VOID");

        service.onReply(late); // the same message again: the inbox drops it, no second void
        assertThat(commandTypes(id))
                .containsExactly(EventType.AUTHORIZE_PAYMENT_V1, EventType.VOID_AUTHORIZATION_V1);
    }

    private double discrepancies(String kind) {
        var c = meters.find("paystream.saga.discrepancy").tag("kind", kind).counter();
        return c == null ? 0 : c.count();
    }

    /**
     * F7-h as it can really happen: AUTHORIZATION_PENDING can't be cancelled (semantic lock), so
     * the race is cancel vs capture on an AUTHORIZED payment. One wins; the other is a 409; one
     * command follows, never both.
     */
    @Test
    void cancelAndCaptureAtTheSameTimeExactlyOneWins() throws Exception {
        double conflictsBefore = conflicts();
        for (int round = 0; round < 10; round++) {
            Merchant m = Merchant.random();
            String id = authorizedManual(m);
            CountDownLatch go = new CountDownLatch(1);

            CompletableFuture<Response> cancel = race(go, () -> cancel(id, m.testKey(), null));
            CompletableFuture<Response> capture = race(go, () -> capture(id, m.testKey(), null));
            go.countDown();
            int cancelled = cancel.get().status();
            int captured = capture.get().status();

            assertThat(List.of(cancelled, captured))
                    .as("round %d: cancel %d, capture %d", round, cancelled, captured)
                    .containsExactlyInAnyOrder(cancelled == 200 ? 200 : 202, 409);
            List<EventType> sent = commandTypes(id);
            assertThat(sent).hasSize(2);
            if (cancelled == 200) {
                assertThat(status(id)).isEqualTo("CANCELLED");
                assertThat(sent.getLast()).isEqualTo(EventType.VOID_AUTHORIZATION_V1);
            } else {
                assertThat(status(id)).isEqualTo("CAPTURE_PENDING");
                assertThat(sent.getLast()).isEqualTo(EventType.CAPTURE_PAYMENT_V1);
            }
        }
        assertThat(conflicts()).as("conflicts retried").isEqualTo(conflictsBefore);
    }

    /**
     * Writers lock the payment row first, so the loser waits and then reads the truth: no deadlock,
     * no optimistic conflict to retry. (Without the lock both insert their history row, whose
     * foreign key shares-locks the payment, then both UPDATE it: deadlock.)
     */
    private double conflicts() {
        return meters.find("paystream.payments.optimistic.conflicts").counters().stream()
                .mapToDouble(c -> c.count())
                .sum();
    }

    private static CompletableFuture<Response> race(CountDownLatch go, Supplier<Response> call) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return call.get();
        });
    }
}

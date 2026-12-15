package com.paystream.payment.saga;

import static com.paystream.payment.support.SagaFixtures.commands;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AuthorizePaymentV1;
import com.paystream.events.payment.PaymentAuthorizationPendingV1;
import com.paystream.events.payment.PaymentMethodType;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.outbox.OutboxTable;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /v1/payments/{id}/confirm} and {@code confirm: true} (design §5.1): one transaction
 * moves the payment to AUTHORIZATION_PENDING, starts the saga and puts AuthorizePayment in the
 * outbox. Nothing calls the bank here (P7-13).
 */
class ConfirmIT extends AbstractPaymentIT {

    private Response confirm(String paymentId, String passport, String key) {
        return send("POST", "/v1/payments/" + paymentId + "/confirm", passport, key, null);
    }

    private Response confirm(String paymentId, String passport) {
        return confirm(paymentId, passport, "confirm-" + UUID.randomUUID());
    }

    private List<EventEnvelope> outbox(String paymentId) {
        return OutboxTable.events(jdbc, IdPrefix.PAYMENT, paymentId);
    }

    private Object saga(String paymentId, String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM saga_instances WHERE id = ?",
                Object.class,
                bytes(paymentUuid(paymentId)));
    }

    @Test
    void confirmIs202PendingWithTheCommandInTheSameTransaction() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        Response r = confirm(id, m.testKey());

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.body().path("status").asString()).isEqualTo("AUTHORIZATION_PENDING");
        List<EventEnvelope> outbox = outbox(id);
        assertThat(outbox)
                .extracting(EventEnvelope::type)
                .containsExactly(
                        EventType.PAYMENT_CREATED_V1,
                        EventType.PAYMENT_AUTHORIZATION_PENDING_V1,
                        EventType.AUTHORIZE_PAYMENT_V1);

        EventEnvelope pending = outbox.get(1);
        EventEnvelope command = outbox.get(2);
        assertThat(((PaymentAuthorizationPendingV1) pending.data()).captureMethod().name())
                .isEqualTo("AUTOMATIC");
        var authorize = (AuthorizePaymentV1) command.data();
        assertThat(authorize.acquirerRequestId()).isEqualTo(id + ":authorize:1");
        assertThat(authorize.amount()).isEqualTo(125_000);
        assertThat(authorize.currency()).isEqualTo("INR");
        assertThat(authorize.paymentMethod().type()).isEqualTo(PaymentMethodType.CARD);
        assertThat(authorize.paymentMethod().token()).isEqualTo("tok_success");
        assertThat(command.merchantId()).isEqualTo(m.id());
        assertThat(command.livemode()).isFalse();
        assertThat(command.correlationId()).isEqualTo(r.header("X-Request-Id"));
        assertThat(command.causationId()).isNull();
        assertThat(command.aggregateVersion()).isEqualTo(pending.aggregateVersion());

        // P7-2: the command's event_id is what a reply must answer
        assertThat(saga(id, "current_step")).isEqualTo("AUTHORIZE");
        assertThat(saga(id, "next_action")).isEqualTo("AWAIT");
        assertThat(saga(id, "operation_key")).isEqualTo(authorize.acquirerRequestId());
        assertThat((byte[]) saga(id, "current_command_id"))
                .isEqualTo(bytes(PublicIds.decode(IdPrefix.EVENT, command.eventId())));
    }

    @Test
    void createWithConfirmIs202AndTwoVersionedEvents() {
        Merchant m = Merchant.random();

        Response r = createPayment(m.testKey(), with("confirm", true));

        assertThat(r.status()).isEqualTo(202);
        String id = r.body().path("id").asString();
        assertThat(r.header("Location")).isEqualTo("/v1/payments/" + id);
        assertThat(r.body().path("status").asString()).isEqualTo("AUTHORIZATION_PENDING");
        List<EventEnvelope> outbox = outbox(id);
        assertThat(outbox)
                .extracting(EventEnvelope::type)
                .containsExactly(
                        EventType.PAYMENT_CREATED_V1,
                        EventType.PAYMENT_AUTHORIZATION_PENDING_V1,
                        EventType.AUTHORIZE_PAYMENT_V1);
        // one transaction, two transitions: each event still has its own version
        assertThat(outbox.get(0).aggregateVersion()).isZero();
        assertThat(outbox.get(1).aggregateVersion()).isEqualTo(1);
    }

    @Test
    void aReplayedConfirmSendsNothingTwice() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        Response first = confirm(id, m.testKey(), "confirm-once");
        Response again = confirm(id, m.testKey(), "confirm-once");

        assertThat(again.status()).isEqualTo(202);
        assertThat(again.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(again.raw().body()).isEqualTo(first.raw().body());
        assertThat(commands(jdbc, id)).hasSize(1);
    }

    @Test
    void confirmingTwiceWithANewKeyIs409() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        confirm(id, m.testKey());

        Response r = confirm(id, m.testKey());

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(commands(jdbc, id)).hasSize(1);
    }

    /** The Phase 3 promise: expired is expired, whether the sweeper ran yet or not. */
    @Test
    void confirmPastExpiresAtIs422EvenBeforeTheSweeperRan() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        jdbc.update(
                "UPDATE payments SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?",
                bytes(paymentUuid(id)));

        Response r = confirm(id, m.testKey());

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("PAYMENT_EXPIRED");
        assertThat(commands(jdbc, id)).isEmpty();
    }

    @Test
    void aCancelledPaymentCanNotBeConfirmed() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        cancel(id, m.testKey(), null);

        assertThat(confirm(id, m.testKey()).status()).isEqualTo(409);
    }

    /** §5.1: the outcome is in flight; the merchant can cancel once it lands (7d: void). */
    @Test
    void aPendingPaymentCanNotBeCancelled() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);
        confirm(id, m.testKey());

        Response r = cancel(id, m.testKey(), null);

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("INVALID_STATE_TRANSITION");
    }

    @Test
    void anotherMerchantsPaymentIsNotFound() {
        String id = createdPaymentId(Merchant.random());

        assertThat(confirm(id, Merchant.random().testKey()).status()).isEqualTo(404);
    }

    @Test
    void confirmNeedsAnIdempotencyKey() {
        Merchant m = Merchant.random();
        String id = createdPaymentId(m);

        assertThat(confirm(id, m.testKey(), null).status()).isEqualTo(400);
    }
}

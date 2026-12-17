package com.paystream.payment.api;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.captured;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.Via;
import com.paystream.events.refund.RefundCreatedV1;
import com.paystream.events.refund.RefundReason;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.outbox.OutboxTable;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/**
 * PR 9a: creating and reading refunds (Phase 9 design §2.2, §5.1, P9-1, P9-2, P9-5). Refunds stay
 * {@code pending} here: nothing answers the command sent to the bank ({@code RefundProcessingIT}
 * does, 9b).
 *
 * <p>{@link #concurrentRefundsNeverExceedTheCapturedAmount} is the evidence for the phase's first
 * exit criterion.
 */
class RefundApiIT extends AbstractPaymentIT {

    @Autowired SagaService saga;

    /** Confirmed AUTOMATIC, approved and captured by the bank: CAPTURED 125,000. */
    private String capturedPayment(Merchant m) {
        Map<String, Object> body = paymentBody();
        body.put("confirm", true);
        String id = createPayment(m.testKey(), body).body().path("id").asString();
        saga.onReply(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        saga.onReply(reply(lastCommand(jdbc, id), captured(id, 125_000)));
        assertThat(paymentRow(id).get("status")).isEqualTo("CAPTURED");
        return id;
    }

    private Response refund(String paymentId, String passport, Object body) {
        return refund(paymentId, passport, "re-" + UUID.randomUUID(), body);
    }

    private Response refund(String paymentId, String passport, String key, Object body) {
        return send("POST", "/v1/payments/" + paymentId + "/refunds", passport, key, body);
    }

    private Map<String, Object> paymentRow(String id) {
        return jdbc.queryForMap(
                "SELECT status, amount_captured, amount_refunded, amount_refund_pending,"
                        + " refund_count, version FROM payments WHERE id = ?",
                bytes(paymentUuid(id)));
    }

    private List<Map<String, Object>> refundRows(String paymentId) {
        return jdbc.queryForList(
                "SELECT sequence, amount, status FROM refunds WHERE payment_id = ? ORDER BY"
                        + " sequence",
                bytes(paymentUuid(paymentId)));
    }

    private List<EventEnvelope> refundEvents(String paymentId) {
        return OutboxTable.events(jdbc, IdPrefix.PAYMENT, paymentId).stream()
                .filter(e -> e.type() == EventType.REFUND_CREATED_V1)
                .toList();
    }

    @Test
    void aPartialRefundIsReservedAndPending() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);

        Response r =
                refund(
                        id,
                        m.testKey(),
                        Map.of(
                                "amount",
                                40_000,
                                "reason",
                                "requested_by_customer",
                                "metadata",
                                Map.of("rma", "R-77")));

        assertThat(r.status()).isEqualTo(202);
        String refundId = r.body().path("id").asString();
        assertThat(refundId).startsWith("re_");
        assertThat(r.header("Location")).isEqualTo("/v1/refunds/" + refundId);
        assertThat(r.header("Idempotency-Replayed")).isEqualTo("false");
        assertThat(r.body().path("object").asString()).isEqualTo("refund");
        assertThat(r.body().path("payment_id").asString()).isEqualTo(id);
        assertThat(r.body().path("amount").asLong()).isEqualTo(40_000);
        assertThat(r.body().path("currency").asString()).isEqualTo("INR");
        assertThat(r.body().path("status").asString()).isEqualTo("pending");
        assertThat(r.body().path("reason").asString()).isEqualTo("requested_by_customer");
        assertThat(r.body().path("metadata").path("rma").asString()).isEqualTo("R-77");
        assertThat(r.body().path("livemode").asBoolean()).isFalse();

        // Reserved, not refunded: the payment's status changes only when money moves (P9-5).
        Response payment = get("/v1/payments/" + id, m.testKey());
        assertThat(payment.body().path("status").asString()).isEqualTo("CAPTURED");
        assertThat(payment.body().path("amount_refunded").asLong()).isZero();
        assertThat(payment.body().path("amount_refund_pending").asLong()).isEqualTo(40_000);
        assertThat(refundRows(id))
                .containsExactly(Map.of("sequence", 1, "amount", 40_000L, "status", "PENDING"));

        // refund.created: keyed by the payment, carrying its version after the reservation
        EventEnvelope event = refundEvents(id).getFirst();
        var data = (RefundCreatedV1) event.data();
        assertThat(data.refundId()).isEqualTo(refundId);
        assertThat(data.paymentId()).isEqualTo(id);
        assertThat(data.amount()).isEqualTo(40_000);
        assertThat(data.reason()).isEqualTo(RefundReason.REQUESTED_BY_CUSTOMER);
        assertThat(event.aggregateId()).isEqualTo(id);
        assertThat(event.aggregateVersion())
                .isEqualTo(((Number) paymentRow(id).get("version")).longValue());
        assertThat(event.correlationId()).isEqualTo(r.header("X-Request-Id"));

        Response read = get("/v1/refunds/" + refundId, m.testKey());
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.body()).isEqualTo(r.body());
    }

    @Test
    void withoutAnAmountEverythingStillAvailableIsRefunded() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        assertThat(refund(id, m.testKey(), Map.of("amount", 25_000)).status()).isEqualTo(202);

        Response rest = refund(id, m.testKey(), null);

        assertThat(rest.status()).isEqualTo(202);
        assertThat(rest.body().path("amount").asLong()).isEqualTo(100_000);
        assertThat(rest.body().has("reason")).isTrue(); // present, null: no reason given
        assertThat(rest.body().path("reason").isNull()).isTrue();
        assertThat(paymentRow(id))
                .containsEntry("amount_refund_pending", 125_000L)
                .containsEntry("refund_count", 2);
        // nothing left: the reserved amounts count, although no refund has succeeded
        Response none = refund(id, m.testKey(), null);
        assertThat(none.status()).isEqualTo(422);
        assertThat(none.code()).isEqualTo("REFUND_EXCEEDS_AVAILABLE");
        assertThat(refundEvents(id)).hasSize(2);
    }

    @Test
    void refundRulesOverHttp() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);

        Response tooMuch = refund(id, m.testKey(), Map.of("amount", 125_001));
        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.code()).isEqualTo("REFUND_EXCEEDS_AVAILABLE");
        assertThat(refund(id, m.testKey(), Map.of("amount", 0)).status()).isEqualTo(400);
        assertThat(refund(id, m.testKey(), Map.of("amount", -5)).status()).isEqualTo(400);
        assertThat(refund(id, m.testKey(), Map.of("reason", "changed_my_mind")).status())
                .isEqualTo(400);
        assertThat(refund(id, m.testKey(), Map.of("amount", "lots")).status()).isEqualTo(400);
        assertThat(
                        refund(id, m.testKey(), Map.of("metadata", Map.of("k", "x".repeat(501))))
                                .status())
                .isEqualTo(400);
        assertThat(refund(id, m.testKey(), null, Map.of()).code())
                .isEqualTo("IDEMPOTENCY_KEY_MISSING");

        // only a captured payment can be refunded
        String created = createdPaymentId(m);
        Response notCaptured = refund(created, m.testKey(), Map.of("amount", 1));
        assertThat(notCaptured.status()).isEqualTo(409);
        assertThat(notCaptured.code()).isEqualTo("REFUND_NOT_ALLOWED");

        // who: another merchant's payment doesn't exist; the other mode's key is told so;
        // a dashboard user may read but not refund (refunds move money: API keys only)
        assertThat(refund(id, Merchant.random().testKey(), Map.of()).status()).isEqualTo(404);
        assertThat(refund(id, m.liveKey(), Map.of()).code()).isEqualTo("MODE_MISMATCH");
        assertThat(refund(id, m.user("OWNER"), Map.of()).status()).isEqualTo(403);
        assertThat(refund(PublicIds.newId(IdPrefix.PAYMENT), m.testKey(), Map.of()).status())
                .isEqualTo(404);
        assertThat(refund("pay_x", m.testKey(), Map.of()).status()).isEqualTo(400); // malformed

        // nothing above reserved anything
        assertThat(paymentRow(id))
                .containsEntry("amount_refund_pending", 0L)
                .containsEntry("refund_count", 0);
        assertThat(refundEvents(id)).isEmpty();
    }

    @Test
    void retrievingARefund() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String refundId =
                refund(id, m.testKey(), Map.of("amount", 1_000)).body().path("id").asString();

        assertThat(get("/v1/refunds/" + refundId, m.user("VIEWER")).status()).isEqualTo(200);
        assertThat(get("/v1/refunds/" + refundId, m.liveKey()).code()).isEqualTo("MODE_MISMATCH");
        assertThat(get("/v1/refunds/" + refundId, Merchant.random().testKey()).status())
                .isEqualTo(404);
        assertThat(get("/v1/refunds/" + PublicIds.newId(IdPrefix.REFUND), m.testKey()).status())
                .isEqualTo(404);
        // a payment id is not a refund id: malformed, like any id with the wrong prefix
        assertThat(get("/v1/refunds/" + id, m.testKey()).status()).isEqualTo(400);
    }

    @Test
    void aRetriedRefundIsReplayedNotRepeated() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);

        Response first = refund(id, m.testKey(), "rma-77", Map.of("amount", 40_000));
        Response again = refund(id, m.testKey(), "rma-77", Map.of("amount", 40_000));

        assertThat(again.status()).isEqualTo(202);
        assertThat(again.header("Idempotency-Replayed")).isEqualTo("true");
        assertThat(again.body()).isEqualTo(first.body());
        assertThat(refundRows(id)).hasSize(1);
        assertThat(paymentRow(id)).containsEntry("amount_refund_pending", 40_000L);
        // the same key for a different refund is a client bug, not a second refund
        assertThat(refund(id, m.testKey(), "rma-77", Map.of("amount", 50_000)).code())
                .isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    /**
     * Exit criterion 1: refunds racing on one payment never add up to more than was captured. 12
     * requests of 30,000 at the same instant on 125,000 captured: exactly 4 fit. Several rounds,
     * because one lucky interleaving proves little.
     */
    @Test
    void concurrentRefundsNeverExceedTheCapturedAmount() throws Exception {
        for (int round = 1; round <= 5; round++) {
            Merchant m = Merchant.random();
            String id = capturedPayment(m);

            List<Response> responses =
                    parallel(12, () -> refund(id, m.testKey(), Map.of("amount", 30_000)));

            assertThat(responses)
                    .as("round %d", round)
                    .extracting(Response::status)
                    .containsOnly(202, 422);
            long accepted = responses.stream().filter(r -> r.status() == 202).count();
            assertThat(accepted).as("round %d accepted", round).isEqualTo(4);
            assertThat(responses.stream().filter(r -> r.status() == 422))
                    .allSatisfy(r -> assertThat(r.code()).isEqualTo("REFUND_EXCEEDS_AVAILABLE"));
            assertThat(paymentRow(id))
                    .containsEntry("amount_refund_pending", 120_000L)
                    .containsEntry("refund_count", 4);
            assertThat(refundRows(id))
                    .extracting(r -> r.get("sequence"))
                    .containsExactly(1, 2, 3, 4);
            assertThat(refundEvents(id)).hasSize(4);
        }
    }

    /**
     * Uneven amounts: whatever the order, the accepted sum never passes the captured amount, and
     * every rejection was a true one. What is left only shrinks, so a rejected amount must be
     * larger than what is left at the end.
     */
    @Test
    void concurrentRefundsOfDifferentAmountsStayWithinTheCapturedAmount() throws Exception {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        long[] amounts = {50_000, 45_000, 40_000, 35_000, 30_000, 25_000, 20_000, 15_000, 10_000};
        AtomicInteger next = new AtomicInteger();
        Map<Long, Integer> statusByAmount = new ConcurrentHashMap<>();

        parallel(
                amounts.length,
                () -> {
                    long amount = amounts[next.getAndIncrement()];
                    Response r = refund(id, m.testKey(), Map.of("amount", amount));
                    statusByAmount.put(amount, r.status());
                    return r;
                });

        assertThat(statusByAmount.values()).containsOnly(202, 422);
        long acceptedSum =
                statusByAmount.entrySet().stream()
                        .filter(e -> e.getValue() == 202)
                        .mapToLong(Map.Entry::getKey)
                        .sum();
        assertThat(acceptedSum).isPositive().isLessThanOrEqualTo(125_000);
        assertThat(paymentRow(id)).containsEntry("amount_refund_pending", acceptedSum);
        long left = 125_000 - acceptedSum;
        assertThat(statusByAmount.entrySet().stream().filter(e -> e.getValue() == 422))
                .allSatisfy(e -> assertThat(e.getKey()).isGreaterThan(left));
        assertThat(refundRows(id))
                .hasSize((int) statusByAmount.values().stream().filter(s -> s == 202).count());
    }

    /** Layer 3 (§2.2): even a write that skips the domain can't commit an over-refund. */
    @Test
    void theDatabaseRefusesAnOverRefund() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        byte[] key = bytes(paymentUuid(id));

        assertThatThrownBy(() ->
                        jdbc.update(
                                "UPDATE payments SET amount_refund_pending = 125001 WHERE id = ?",
                                key))
                // MySQL error 3819 isn't in Spring's error-code table: a generic
                // DataAccessException whose message names the rule (as in PaymentRepositoryIT)
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("Check constraint 'chk_pay_refunded'");
        assertThatThrownBy(() ->
                        jdbc.update(
                                "UPDATE payments SET amount_refunded = 100000,"
                                        + " amount_refund_pending = 25001 WHERE id = ?",
                                key))
                .hasMessageContaining("chk_pay_refunded");
        assertThatThrownBy(() ->
                        jdbc.update(
                                "UPDATE payments SET amount_refund_pending = -1 WHERE id = ?", key))
                .hasMessageContaining("chk_pay_refunded");
        assertThat(
                        jdbc.update(
                                "UPDATE payments SET amount_refunded = 100000,"
                                        + " amount_refund_pending = 25000 WHERE id = ?",
                                key))
                .isEqualTo(1); // exactly the captured amount is fine
    }

    /** One bank operation per refund number: a second refund #1 of a payment can't exist. */
    @Test
    void aRefundNumberIsUsedOnce() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        refund(id, m.testKey(), Map.of("amount", 1_000));

        assertThatThrownBy(() ->
                        jdbc.update(
                                "INSERT INTO refunds (id, payment_id, merchant_id, livemode,"
                                        + " sequence, amount, currency, status, created_at,"
                                        + " updated_at) SELECT ?, id, merchant_id, livemode, 1,"
                                        + " 500, currency, 'PENDING', NOW(6), NOW(6) FROM payments"
                                        + " WHERE id = ?",
                                bytes(UUID.randomUUID()),
                                bytes(paymentUuid(id))))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uk_refund_sequence");
    }
}

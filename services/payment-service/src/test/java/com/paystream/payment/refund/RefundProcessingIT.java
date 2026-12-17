package com.paystream.payment.refund;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.captured;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.OperationFailedV1;
import com.paystream.events.authorization.OperationFailureCode;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.RefundFailedReplyV1;
import com.paystream.events.authorization.RefundPaymentV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.events.refund.RefundFailedV1;
import com.paystream.events.refund.RefundSucceededV1;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.outbox.OutboxTable;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PR 9b: refunds at the bank, inside payment-service (Phase 9 design §2.3, §6.1, §8 "IT (Kafka)"
 * minus Kafka: the test calls the processor the reply listener calls, and plays
 * authorization-service from the outbox). {@code SagaFlowIT} covers the dispatch through Kafka.
 */
class RefundProcessingIT extends AbstractPaymentIT {

    @Autowired SagaService saga;
    @Autowired RefundProcessor processor;
    @Autowired RefundScheduler scheduler;

    private String capturedPayment(Merchant m) {
        Map<String, Object> body = paymentBody();
        body.put("confirm", true);
        String id = createPayment(m.testKey(), body).body().path("id").asString();
        saga.onReply(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        saga.onReply(reply(lastCommand(jdbc, id), captured(id, 125_000)));
        return id;
    }

    private String refund(Merchant m, String paymentId, long amount) {
        Response r =
                send(
                        "POST",
                        "/v1/payments/" + paymentId + "/refunds",
                        m.testKey(),
                        "re-" + UUID.randomUUID(),
                        Map.of("amount", amount));
        assertThat(r.status()).isEqualTo(202);
        return r.body().path("id").asString();
    }

    private Map<String, Object> refundRow(String refundId) {
        return jdbc.queryForMap(
                "SELECT status, step, next_action, step_attempt, stuck_reason, failure_code,"
                        + " acquirer_reference, resolved_via FROM refunds WHERE id = ?",
                bytes(com.paystream.common.id.PublicIds.decode(IdPrefix.REFUND, refundId)));
    }

    private Map<String, Object> paymentRow(String id) {
        return jdbc.queryForMap(
                "SELECT status, amount_refunded, amount_refund_pending FROM payments WHERE id = ?",
                bytes(paymentUuid(id)));
    }

    private List<EventEnvelope> events(String paymentId, EventType type) {
        return OutboxTable.events(jdbc, IdPrefix.PAYMENT, paymentId).stream()
                .filter(e -> e.type() == type)
                .toList();
    }

    private static String key(String paymentId, int n) {
        return AcquirerRequestIds.of(paymentId, AcquirerOperation.REFUND, n);
    }

    private static RefundSucceededReplyV1 succeeded(String id, int n, long amount, Via via) {
        return new RefundSucceededReplyV1(id, key(id, n), amount, "INR", "acq_r" + n, via);
    }

    private static OperationOutcomeUnknownV1 unknown(String id, int n) {
        return new OperationOutcomeUnknownV1(
                id, AcquirerOperation.REFUND, key(id, n), UnknownOutcomeReason.TIMEOUT);
    }

    /** §6.1: created and sent in one transaction; the bank's success settles payment and refund. */
    @Test
    void aPartialThenAFinalRefundEndToEnd() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);

        String re1 = refund(m, id, 40_000);
        EventEnvelope command = lastCommand(jdbc, id);
        var c = (RefundPaymentV1) command.data();
        assertThat(c.acquirerRequestId()).isEqualTo(id + ":refund:1");
        assertThat(c.captureRequestId()).isEqualTo(id + ":capture:1");
        assertThat(c.amount()).isEqualTo(40_000);
        assertThat(refundRow(re1))
                .containsEntry("status", "PENDING")
                .containsEntry("step", "REFUND")
                .containsEntry("next_action", "AWAIT");

        EventEnvelope ok = reply(command, succeeded(id, 1, 40_000, Via.REQUEST));
        processor.onReply(ok);

        assertThat(refundRow(re1))
                .containsEntry("status", "SUCCEEDED")
                .containsEntry("step", null)
                .containsEntry("next_action", null)
                .containsEntry("acquirer_reference", "acq_r1")
                .containsEntry("resolved_via", "REQUEST");
        assertThat(paymentRow(id))
                .containsEntry("status", "PARTIALLY_REFUNDED")
                .containsEntry("amount_refunded", 40_000L)
                .containsEntry("amount_refund_pending", 0L);
        var event = (RefundSucceededV1) events(id, EventType.REFUND_SUCCEEDED_V1).getFirst().data();
        assertThat(event.refundId()).isEqualTo(re1);
        assertThat(event.amount()).isEqualTo(40_000);
        assertThat(event.amountRefunded()).isEqualTo(40_000);
        assertThat(event.paymentStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(event.acquirerRequestId()).isEqualTo(id + ":refund:1");
        assertThat(get("/v1/refunds/" + re1, m.testKey()).body().path("status").asString())
                .isEqualTo("succeeded");

        String re2 = refund(m, id, 85_000);
        processor.onReply(reply(lastCommand(jdbc, id), succeeded(id, 2, 85_000, Via.REQUEST)));

        assertThat(paymentRow(id))
                .containsEntry("status", "REFUNDED")
                .containsEntry("amount_refunded", 125_000L);
        var last = (RefundSucceededV1) events(id, EventType.REFUND_SUCCEEDED_V1).getLast().data();
        assertThat(last.refundId()).isEqualTo(re2);
        assertThat(last.paymentStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(last.amountRefunded()).isEqualTo(125_000);
    }

    /** The bank says no: the refund FAILED, and its amount can be refunded again. */
    @Test
    void aDeclinedRefundReleasesItsAmount() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 125_000);

        processor.onReply(
                reply(
                        lastCommand(jdbc, id),
                        new RefundFailedReplyV1(
                                id, key(id, 1), "refund_not_allowed", Via.REQUEST)));

        assertThat(refundRow(re1))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", "refund_not_allowed")
                .containsEntry("step", null);
        assertThat(paymentRow(id))
                .containsEntry("status", "CAPTURED")
                .containsEntry("amount_refund_pending", 0L);
        var failed = (RefundFailedV1) events(id, EventType.REFUND_FAILED_V1).getFirst().data();
        assertThat(failed.failureCode()).isEqualTo("refund_not_allowed");
        assertThat(get("/v1/refunds/" + re1, m.testKey()).body().path("failure_code").asString())
                .isEqualTo("refund_not_allowed");

        // a new refund, a new number: a failed refund is never renumbered (P9-4)
        refund(m, id, 125_000);
        assertThat(((RefundPaymentV1) lastCommand(jdbc, id).data()).acquirerRequestId())
                .isEqualTo(id + ":refund:2");
    }

    @Test
    void aRefundTheBankNeverProcessedFailsInPaystreamWords() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 1_000);

        processor.onReply(
                reply(
                        lastCommand(jdbc, id),
                        new OperationFailedV1(
                                id,
                                AcquirerOperation.REFUND,
                                key(id, 1),
                                OperationFailureCode.NOT_PROCESSED)));

        assertThat(refundRow(re1))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", "acquirer_not_processed");
    }

    /**
     * Phase 11 (P11-4, F11-e payment side): the bank never received the refund. It stays pending
     * with its amount reserved, is sent again as {@code refund:1001} after the pause, and that try
     * settles it. A late copy of the first try's failure changes nothing.
     */
    @Test
    void aRefundTheBankNeverReceivedIsSentAgainAsANewTry() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 40_000);
        EventEnvelope first = lastCommand(jdbc, id);
        OperationFailedV1 unreachable =
                new OperationFailedV1(
                        id,
                        AcquirerOperation.REFUND,
                        key(id, 1),
                        OperationFailureCode.ACQUIRER_UNREACHABLE);
        double retries = meters.counter("paystream.refunds.retries").count();

        processor.onReply(reply(first, unreachable));

        assertThat(refundRow(re1))
                .containsEntry("status", "PENDING")
                .containsEntry("step", "REFUND")
                .containsEntry("next_action", "SEND");
        assertThat(paymentRow(id)).containsEntry("amount_refund_pending", 40_000L);
        assertThat(get("/v1/refunds/" + re1, m.testKey()).body().path("status").asString())
                .isEqualTo("pending");

        assertThat(scheduler.runDue(Instant.now().plusSeconds(2))).isEqualTo(1);
        EventEnvelope second = lastCommand(jdbc, id);
        var c = (RefundPaymentV1) second.data();
        assertThat(c.acquirerRequestId()).isEqualTo(id + ":refund:1001");
        assertThat(c.captureRequestId()).isEqualTo(id + ":capture:1");
        assertThat(c.amount()).isEqualTo(40_000);
        assertThat(meters.counter("paystream.refunds.retries").count()).isEqualTo(retries + 1);

        processor.onReply(reply(first, unreachable)); // a late copy: stale
        processor.onReply(reply(second, succeeded(id, 1001, 40_000, Via.REQUEST)));

        assertThat(refundRow(re1)).containsEntry("status", "SUCCEEDED");
        assertThat(paymentRow(id))
                .containsEntry("status", "PARTIALLY_REFUNDED")
                .containsEntry("amount_refunded", 40_000L);
        var event = (RefundSucceededV1) events(id, EventType.REFUND_SUCCEEDED_V1).getFirst().data();
        // reconciliation matches the bank's file by this id: the try that went through
        assertThat(event.acquirerRequestId()).isEqualTo(id + ":refund:1001");
    }

    /** F9-c: unknown → inquiries with backoff → found; the refund itself is never sent again. */
    @Test
    void anUnknownRefundIsResolvedByInquiry() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 40_000);

        processor.onReply(reply(lastCommand(jdbc, id), unknown(id, 1)));
        assertThat(refundRow(re1))
                .containsEntry("step", "INQUIRE")
                .containsEntry("next_action", "SEND");
        assertThat(scheduler.runDue(Instant.now())).isZero(); // not due for 2 s

        assertThat(scheduler.runDue(Instant.now().plusSeconds(3))).isEqualTo(1);
        EventEnvelope inquiry = lastCommand(jdbc, id);
        var i = (InquireStatusV1) inquiry.data();
        assertThat(i.operation()).isEqualTo(AcquirerOperation.REFUND);
        assertThat(i.acquirerRequestId()).isEqualTo(id + ":refund:1");

        processor.onReply(reply(inquiry, succeeded(id, 1, 40_000, Via.INQUIRY)));

        assertThat(refundRow(re1))
                .containsEntry("status", "SUCCEEDED")
                .containsEntry("resolved_via", "INQUIRY");
        assertThat(paymentRow(id)).containsEntry("status", "PARTIALLY_REFUNDED");
        assertThat(
                        OutboxTable.events(jdbc, IdPrefix.PAYMENT, id).stream()
                                .filter(e -> e.type() == EventType.REFUND_PAYMENT_V1)
                                .count())
                .isOne();
    }

    /** F9-d: the inquiry budget runs out → STUCK, still "pending" to the merchant; gauged. */
    @Test
    void whenTheBankNeverSaysTheRefundIsStuck() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 40_000);

        processor.onReply(reply(lastCommand(jdbc, id), unknown(id, 1)));
        Instant now = Instant.now();
        for (int n = 0; n < 4; n++) { // inquiry-backoff: 2s, 10s, 60s, 5m
            now = now.plusSeconds(301);
            assertThat(scheduler.runDue(now)).isEqualTo(1);
            processor.onReply(reply(lastCommand(jdbc, id), unknown(id, 1)));
        }

        assertThat(refundRow(re1))
                .containsEntry("status", "PENDING")
                .containsEntry("step", "STUCK")
                .containsEntry("stuck_reason", "inquiry_budget_spent")
                .containsEntry("next_action", null)
                .containsEntry("step_attempt", 4);
        assertThat(scheduler.runDue(now.plusSeconds(3600))).isZero();
        scheduler.refreshGauges(now);
        assertThat(meters.get("paystream.refunds.stuck").gauge().value()).isGreaterThanOrEqualTo(1);
        assertThat(get("/v1/refunds/" + re1, m.testKey()).body().path("status").asString())
                .isEqualTo("pending");
        assertThat(paymentRow(id)).containsEntry("amount_refund_pending", 40_000L);
    }

    /** The same reply twice is applied once; a reply to an older command is ignored. */
    @Test
    void duplicatesAndStaleRepliesChangeNothing() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        refund(m, id, 40_000);
        EventEnvelope command = lastCommand(jdbc, id);
        processor.onReply(reply(command, unknown(id, 1)));
        scheduler.runDue(Instant.now().plusSeconds(3));
        EventEnvelope ok = reply(lastCommand(jdbc, id), succeeded(id, 1, 40_000, Via.INQUIRY));

        processor.onReply(ok);
        processor.onReply(ok);
        processor.onReply(reply(command, succeeded(id, 1, 40_000, Via.REQUEST)));

        assertThat(paymentRow(id)).containsEntry("amount_refunded", 40_000L);
        assertThat(events(id, EventType.REFUND_SUCCEEDED_V1)).hasSize(1);
    }

    /** §2.3: the bank refunded a refund we called FAILED: counted and logged, nothing booked. */
    @Test
    void aLateSuccessForAFailedRefundIsADiscrepancy() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 40_000);
        EventEnvelope command = lastCommand(jdbc, id);
        processor.onReply(
                reply(
                        command,
                        new OperationFailedV1(
                                id,
                                AcquirerOperation.REFUND,
                                key(id, 1),
                                OperationFailureCode.NOT_PROCESSED)));
        double before = discrepancies();

        processor.onReply(reply(command, succeeded(id, 1, 40_000, Via.INQUIRY)));

        assertThat(discrepancies()).isEqualTo(before + 1);
        assertThat(refundRow(re1)).containsEntry("status", "FAILED");
        assertThat(paymentRow(id)).containsEntry("amount_refunded", 0L);
    }

    private double discrepancies() {
        var c = meters.find("paystream.refunds.discrepancy").tag("kind", "late_refund").counter();
        return c == null ? 0 : c.count();
    }
}

package com.paystream.payment.resolution;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.captured;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static com.paystream.payment.support.SagaFixtures.unknown;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.Topics;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.Card;
import com.paystream.events.authorization.OperationOutcomeUnknownV1;
import com.paystream.events.authorization.UnknownOutcomeReason;
import com.paystream.events.authorization.Via;
import com.paystream.events.payment.CardBrand;
import com.paystream.events.reconciliation.OutcomeResolvedV1;
import com.paystream.events.reconciliation.ResolvedOutcome;
import com.paystream.payment.refund.RefundProcessor;
import com.paystream.payment.refund.RefundScheduler;
import com.paystream.payment.saga.SagaScheduler;
import com.paystream.payment.saga.SagaService;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.outbox.OutboxTable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * PR 9d, the exit criterion "STUCK resolved from the acquirer's file": a payment and a refund the
 * bank never answered, then {@code reconciliation.outcome_resolved} through a real Kafka. The test
 * plays authorization-service by calling the reply handlers, and reconciliation-service by
 * publishing the resolution.
 */
@Import({KafkaContainerConfig.class, ResolutionIT.ReconciliationTopic.class})
@TestPropertySource(
        properties = {
            "paystream.kafka.provision-topics=true",
            "paystream.resolutions.consumer.enabled=true"
        })
class ResolutionIT extends AbstractPaymentIT {

    private static final EventCodec CODEC = new EventCodec();

    @Autowired KafkaTemplate<String, byte[]> kafka;
    @Autowired SagaService saga;
    @Autowired SagaScheduler sagaScheduler;
    @Autowired RefundProcessor refunds;
    @Autowired RefundScheduler refundScheduler;

    /** reconciliation-service provisions it in production. */
    @TestConfiguration(proxyBeanMethods = false)
    static class ReconciliationTopic {
        @Bean
        NewTopic reconciliationEventsTopic() {
            return new NewTopic(
                    Topics.RECONCILIATION_EVENTS.name(),
                    Topics.RECONCILIATION_EVENTS.partitions(),
                    (short) 1);
        }
    }

    @Test
    void aStuckPaymentIsResolvedFromTheFileAndCaptured() {
        Merchant m = Merchant.random();
        String id = stuckPayment(m);
        assertThat(sagaColumn(id, "status")).isEqualTo("STUCK");
        String auth = AcquirerRequestIds.of(id, AcquirerOperation.AUTHORIZE, 1);

        EventEnvelope resolution =
                resolution(
                        m,
                        new OutcomeResolvedV1(
                                id,
                                AcquirerOperation.AUTHORIZE,
                                auth,
                                ResolvedOutcome.SUCCEEDED,
                                "2026-12-15",
                                125_000L,
                                "INR",
                                "acq_ref_file",
                                "A1B2C3",
                                new Card(CardBrand.VISA, "4242"),
                                null,
                                Instant.now()));
        publish(resolution);
        awaitStatus(id, "CAPTURE_PENDING");

        EventEnvelope capture = lastCommand(jdbc, id);
        assertThat(((CapturePaymentV1) capture.data()).authorizationRequestId()).isEqualTo(auth);
        assertThat(capture.causationId()).isEqualTo(resolution.eventId());
        assertThat(sagaColumn(id, "status")).isEqualTo("RUNNING");
        assertThat(sagaColumn(id, "stuck_reason")).isNull();

        saga.onReply(reply(capture, captured(id, 125_000)));
        assertThat(status(id)).isEqualTo("CAPTURED");
        assertThat(
                        get("/v1/payments/" + id, m.testKey())
                                .body()
                                .path("payment_method")
                                .path("last4")
                                .asString())
                .isEqualTo("4242");
    }

    @Test
    void aStuckRefundIsResolvedFromTheFile() {
        Merchant m = Merchant.random();
        String id = capturedPayment(m);
        String re1 = refund(m, id, 40_000);
        String key = AcquirerRequestIds.of(id, AcquirerOperation.REFUND, 1);
        OperationOutcomeUnknownV1 unknown =
                new OperationOutcomeUnknownV1(
                        id, AcquirerOperation.REFUND, key, UnknownOutcomeReason.TIMEOUT);
        refunds.onReply(reply(lastCommand(jdbc, id), unknown));
        Instant now = Instant.now();
        for (int n = 0; n < 4; n++) {
            now = now.plusSeconds(301);
            refundScheduler.runDue(now);
            refunds.onReply(reply(lastCommand(jdbc, id), unknown));
        }
        assertThat(refundColumn(re1, "step")).isEqualTo("STUCK");

        publish(
                resolution(
                        m,
                        new OutcomeResolvedV1(
                                id,
                                AcquirerOperation.REFUND,
                                key,
                                ResolvedOutcome.SUCCEEDED,
                                "2026-12-15",
                                40_000L,
                                "INR",
                                "acq_r_file",
                                null,
                                null,
                                null,
                                Instant.now())));
        await(() -> "SUCCEEDED".equals(refundColumn(re1, "status")));

        assertThat(refundColumn(re1, "resolved_via")).isEqualTo("RECONCILIATION");
        assertThat(refundColumn(re1, "acquirer_reference")).isEqualTo("acq_r_file");
        assertThat(status(id)).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(
                        OutboxTable.events(jdbc, IdPrefix.PAYMENT, id).stream()
                                .filter(e -> e.type() == EventType.REFUND_SUCCEEDED_V1))
                .hasSize(1);
    }

    /**
     * Applied once (the inbox); a resolution the saga no longer waits for is stale; poison goes to
     * this consumer's own dead-letter topic and the partition keeps moving.
     */
    @Test
    void duplicatesStaleResolutionsAndPoisonChangeNothing() {
        Merchant m = Merchant.random();
        String id = stuckPayment(m);
        String auth = AcquirerRequestIds.of(id, AcquirerOperation.AUTHORIZE, 1);
        EventEnvelope notProcessed =
                resolution(
                        m,
                        new OutcomeResolvedV1(
                                id,
                                AcquirerOperation.AUTHORIZE,
                                auth,
                                ResolvedOutcome.NOT_PROCESSED,
                                "2026-12-15",
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                Instant.now()));
        double duplicates = counter("duplicate");
        double stale = counter("stale");

        publishRaw(id, "{not json".getBytes(StandardCharsets.UTF_8));
        publish(notProcessed);
        publish(notProcessed);
        // a second file run's answer (new event id) after the saga ended
        publish(resolution(m, (OutcomeResolvedV1) notProcessed.data()));

        await(() -> counter("duplicate") >= duplicates + 1 && counter("stale") >= stale + 1);
        assertThat(status(id)).isEqualTo("DECLINED");
        assertThat(sagaColumn(id, "status")).isEqualTo("COMPLETED");
        assertThat(
                        meters.find("paystream.consumer.dlt")
                                .tag("group", SagaService.RESOLUTIONS_GROUP)
                                .counter()
                                .count())
                .isGreaterThanOrEqualTo(1);
    }

    // --- helpers ---------------------------------------------------------------------------

    /** Confirmed; the authorize and all four inquiries answered "unknown": STUCK. */
    private String stuckPayment(Merchant m) {
        String id = createPayment(m.testKey(), with("confirm", true)).body().path("id").asString();
        saga.onReply(reply(lastCommand(jdbc, id), unknown(id, AcquirerOperation.AUTHORIZE)));
        Instant now = Instant.now();
        for (int n = 0; n < 4; n++) { // inquiry-backoff: 2s, 10s, 60s, 5m
            now = now.plusSeconds(301);
            sagaScheduler.runDue(now);
            saga.onReply(reply(lastCommand(jdbc, id), unknown(id, AcquirerOperation.AUTHORIZE)));
        }
        return id;
    }

    private String capturedPayment(Merchant m) {
        String id = createPayment(m.testKey(), with("confirm", true)).body().path("id").asString();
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

    private static EventEnvelope resolution(Merchant m, OutcomeResolvedV1 data) {
        return EventEnvelope.builder(data)
                .aggregateVersion(0)
                .merchantId(m.id())
                .livemode(false)
                .occurredAt(Instant.now())
                .producer("reconciliation-service")
                .correlationId("recon_run_test")
                .build();
    }

    private void publish(EventEnvelope e) {
        publishRaw(e.aggregateId(), CODEC.encode(e));
    }

    private void publishRaw(String key, byte[] value) {
        try {
            kafka.send(Topics.RECONCILIATION_EVENTS.name(), key, value).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private double counter(String verdict) {
        var c = meters.find("paystream.saga.resolutions").tag("verdict", verdict).counter();
        return c == null ? 0 : c.count();
    }

    private String status(String id) {
        return jdbc.queryForObject(
                "SELECT status FROM payments WHERE id = ?", String.class, bytes(paymentUuid(id)));
    }

    private Object sagaColumn(String id, String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM saga_instances WHERE id = ?",
                Object.class,
                bytes(paymentUuid(id)));
    }

    private Object refundColumn(String refundId, String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM refunds WHERE id = ?",
                Object.class,
                bytes(PublicIds.decode(IdPrefix.REFUND, refundId)));
    }

    private void awaitStatus(String id, String expected) {
        await(() -> expected.equals(status(id)));
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 30 s");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}

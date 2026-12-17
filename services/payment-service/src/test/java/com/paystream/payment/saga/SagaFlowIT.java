package com.paystream.payment.saga;

import static com.paystream.payment.support.SagaFixtures.approved;
import static com.paystream.payment.support.SagaFixtures.captured;
import static com.paystream.payment.support.SagaFixtures.commands;
import static com.paystream.payment.support.SagaFixtures.key;
import static com.paystream.payment.support.SagaFixtures.lastCommand;
import static com.paystream.payment.support.SagaFixtures.reply;
import static com.paystream.payment.support.SagaFixtures.unknown;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import com.paystream.events.EventEnvelope;
import com.paystream.events.EventType;
import com.paystream.events.authorization.AcquirerOperation;
import com.paystream.events.authorization.AcquirerRequestIds;
import com.paystream.events.authorization.CaptureFailedV1;
import com.paystream.events.authorization.CapturePaymentV1;
import com.paystream.events.authorization.InquireStatusV1;
import com.paystream.events.authorization.RefundSucceededReplyV1;
import com.paystream.events.authorization.Via;
import com.paystream.events.authorization.VoidAuthorizationV1;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.outbox.OutboxTable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * The saga end to end inside payment-service, through a real Kafka (design §8, exit criterion
 * "duplicate and out-of-order replies"). The test plays authorization-service: it reads each
 * command from the outbox and publishes the reply.
 */
@Import({KafkaContainerConfig.class, SagaFlowIT.RepliesTopic.class})
@TestPropertySource(
        properties = {
            "paystream.kafka.provision-topics=true",
            "paystream.saga.consumer.enabled=true"
        })
class SagaFlowIT extends AbstractPaymentIT {

    private static final EventCodec CODEC = new EventCodec();

    @Autowired KafkaTemplate<String, byte[]> kafka;
    @Autowired KafkaContainer broker;
    @Autowired SagaScheduler scheduler;

    /** authorization-service provisions it in production. */
    @TestConfiguration(proxyBeanMethods = false)
    static class RepliesTopic {
        @Bean
        NewTopic authorizationRepliesTopic() {
            return new NewTopic(
                    SagaTopics.REPLIES.name(), SagaTopics.REPLIES.partitions(), (short) 1);
        }
    }

    @Test
    void approvedThenCapturedEndToEnd() {
        Merchant m = Merchant.random();
        String id = confirmedPayment(m);
        EventEnvelope authorize = lastCommand(jdbc, id);

        EventEnvelope approval = reply(authorize, approved(id, 125_000, Via.REQUEST));
        publish(approval);
        awaitStatus(id, "CAPTURE_PENDING");

        EventEnvelope capture = lastCommand(jdbc, id);
        var c = (CapturePaymentV1) capture.data();
        assertThat(c.acquirerRequestId()).isEqualTo(key(id, AcquirerOperation.CAPTURE));
        assertThat(c.authorizationRequestId()).isEqualTo(key(id, AcquirerOperation.AUTHORIZE));
        assertThat(c.amount()).isEqualTo(125_000);
        assertThat(capture.causationId()).isEqualTo(approval.eventId());
        assertThat(capture.correlationId()).isEqualTo(authorize.correlationId());

        publish(reply(capture, captured(id, 125_000)));
        awaitStatus(id, "CAPTURED");

        Response got = get("/v1/payments/" + id, m.testKey());
        assertThat(got.body().path("amount_authorized").asLong()).isEqualTo(125_000);
        assertThat(got.body().path("amount_captured").asLong()).isEqualTo(125_000);
        assertThat(got.body().path("amount_capturable").asLong()).isZero();
        assertThat(got.body().path("payment_method").path("brand").asString()).isEqualTo("visa");
        assertThat(got.body().path("payment_method").path("last4").asString()).isEqualTo("4242");
        assertThat(got.body().path("authorized_at").isNull()).isFalse();
        assertThat(got.body().path("captured_at").isNull()).isFalse();

        List<EventEnvelope> outbox = OutboxTable.events(jdbc, IdPrefix.PAYMENT, id);
        assertThat(outbox)
                .extracting(EventEnvelope::type)
                .containsExactly(
                        EventType.PAYMENT_CREATED_V1,
                        EventType.PAYMENT_AUTHORIZATION_PENDING_V1,
                        EventType.AUTHORIZE_PAYMENT_V1,
                        EventType.PAYMENT_AUTHORIZED_V1,
                        EventType.PAYMENT_CAPTURE_PENDING_V1,
                        EventType.CAPTURE_PAYMENT_V1,
                        EventType.PAYMENT_CAPTURED_V1);
        // every payment event has its own, increasing version (one per transition)
        assertThat(
                        outbox.stream()
                                .filter(e -> e.eventType().startsWith("payment."))
                                .map(EventEnvelope::aggregateVersion))
                .containsExactly(0L, 1L, 2L, 3L, 4L);
        assertThat(sagaColumn(id, "status")).isEqualTo("COMPLETED");
        // the status history names the reply that caused each acquirer transition
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM payment_status_history WHERE payment_id = ?"
                                    + " AND to_status = 'AUTHORIZED' AND causation_event_id = ?",
                                Integer.class,
                                bytes(paymentUuid(id)),
                                bytes(PublicIds.decode(IdPrefix.EVENT, approval.eventId()))))
                .isEqualTo(1);
    }

    /** F7-f: the same reply twice (relay resend, redelivery) is applied once: the inbox. */
    @Test
    void aDuplicateReplyIsAppliedOnce() {
        String id = confirmedPayment(Merchant.random());
        EventEnvelope approval = reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST));
        double duplicates = counter("paystream.saga.replies.duplicate");

        publish(approval);
        publish(approval);

        await(() -> counter("paystream.saga.replies.duplicate") >= duplicates + 1);
        assertThat(status(id)).isEqualTo("CAPTURE_PENDING");
        assertThat(commands(jdbc, id))
                .extracting(EventEnvelope::type)
                .containsExactly(EventType.AUTHORIZE_PAYMENT_V1, EventType.CAPTURE_PAYMENT_V1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM processed_events WHERE consumer_group = ?"
                                        + " AND event_id = ?",
                                Integer.class,
                                SagaService.GROUP,
                                bytes(PublicIds.decode(IdPrefix.EVENT, approval.eventId()))))
                .isEqualTo(1);
    }

    /**
     * F7-g, out of order: a capture result arrives before the authorization result it depends on.
     * It answers no command the saga sent, so it is ignored; the real flow then completes.
     */
    @Test
    void aReplyToNoCurrentCommandIsIgnoredAndTheFlowContinues() {
        String id = confirmedPayment(Merchant.random());
        EventEnvelope authorize = lastCommand(jdbc, id);
        double stale = counter("paystream.saga.replies.stale");

        EventEnvelope early =
                EventEnvelope.builder(captured(id, 125_000))
                        .aggregateVersion(1)
                        .merchantId(authorize.merchantId())
                        .livemode(false)
                        .occurredAt(Instant.now())
                        .producer("authorization-service")
                        .causationId(PublicIds.newId(IdPrefix.EVENT)) // a command we never sent
                        .build();
        publish(early);
        await(() -> counter("paystream.saga.replies.stale") >= stale + 1);
        assertThat(status(id)).isEqualTo("AUTHORIZATION_PENDING");

        publish(reply(authorize, approved(id, 125_000, Via.REQUEST)));
        awaitStatus(id, "CAPTURE_PENDING");
        publish(reply(lastCommand(jdbc, id), captured(id, 125_000)));
        awaitStatus(id, "CAPTURED");
    }

    /** F7-a: §6.2, the exit criterion "timeout → UNKNOWN → inquiry resolves". */
    @Test
    void unknownThenAnInquiryFindsTheApproval() {
        String id = confirmedPayment(Merchant.random());

        publish(reply(lastCommand(jdbc, id), unknown(id, AcquirerOperation.AUTHORIZE)));
        awaitStatus(id, "OUTCOME_UNKNOWN");
        assertThat(sagaColumn(id, "current_step")).isEqualTo("INQUIRE");
        assertThat(commands(jdbc, id)).hasSize(1); // nothing resent (P7-3)

        // the scheduler, as if the inquiry backoff (2 s) has passed
        scheduler.runDue(Instant.now().plusSeconds(3));
        EventEnvelope inquiry = lastCommand(jdbc, id);
        var inquire = (InquireStatusV1) inquiry.data();
        assertThat(inquire.operation()).isEqualTo(AcquirerOperation.AUTHORIZE);
        assertThat(inquire.acquirerRequestId()).isEqualTo(key(id, AcquirerOperation.AUTHORIZE));

        publish(reply(inquiry, approved(id, 125_000, Via.INQUIRY)));
        awaitStatus(id, "CAPTURE_PENDING");
    }

    /** P7-7: nobody will capture an AUTOMATIC payment by hand, so a failed capture voids. */
    @Test
    void aFailedAutomaticCaptureCancelsThePaymentAndVoidsTheHold() {
        String id = confirmedPayment(Merchant.random());
        publish(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        awaitStatus(id, "CAPTURE_PENDING");

        publish(
                reply(
                        lastCommand(jdbc, id),
                        new CaptureFailedV1(
                                id,
                                key(id, AcquirerOperation.CAPTURE),
                                "authorization_expired",
                                Via.REQUEST)));
        awaitStatus(id, "CANCELLED");

        var voidCommand = (VoidAuthorizationV1) lastCommand(jdbc, id).data();
        assertThat(voidCommand.acquirerRequestId()).isEqualTo(key(id, AcquirerOperation.VOID));
        PaymentCancelledV1 cancelled =
                (PaymentCancelledV1)
                        OutboxTable.events(jdbc, IdPrefix.PAYMENT, id).stream()
                                .filter(e -> e.type() == EventType.PAYMENT_CANCELLED_V1)
                                .findFirst()
                                .orElseThrow()
                                .data();
        assertThat(cancelled.previousStatus()).isEqualTo(PaymentStatus.AUTHORIZED);
        assertThat(cancelled.cancellationReason().name()).isEqualTo("CAPTURE_FAILED");
        assertThat(sagaColumn(id, "current_step")).isEqualTo("VOID");
    }

    /** F7-k: poison goes to the dead-letter topic; the partition keeps moving. */
    @Test
    void anUndecodableReplyIsDeadLetteredAndTheNextReplyStillApplies() {
        String id = confirmedPayment(Merchant.random());
        byte[] poison = "{not json".getBytes(StandardCharsets.UTF_8);

        publishRaw(id, poison); // same key: same partition as the next reply
        publish(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));

        awaitStatus(id, "CAPTURE_PENDING");
        assertThat(deadLetters(id)).extracting(ConsumerRecord::value).containsExactly(poison);
    }

    /**
     * 9b, design §2.3: refund replies share the reply topic, the consumer group and the inbox, and
     * are dispatched by operation. A refund and a payment reply on the same partition both apply.
     */
    @Test
    void aRefundReplyIsDispatchedToTheRefundProcessor() {
        Merchant m = Merchant.random();
        String id = confirmedPayment(m);
        publish(reply(lastCommand(jdbc, id), approved(id, 125_000, Via.REQUEST)));
        awaitStatus(id, "CAPTURE_PENDING");
        publish(reply(lastCommand(jdbc, id), captured(id, 125_000)));
        awaitStatus(id, "CAPTURED");

        Response r =
                send(
                        "POST",
                        "/v1/payments/" + id + "/refunds",
                        m.testKey(),
                        "re-" + UUID.randomUUID(),
                        Map.of("amount", 40_000));
        assertThat(r.status()).isEqualTo(202);
        EventEnvelope refund = lastCommand(jdbc, id);
        assertThat(refund.type()).isEqualTo(EventType.REFUND_PAYMENT_V1);

        publish(
                reply(
                        refund,
                        new RefundSucceededReplyV1(
                                id,
                                AcquirerRequestIds.of(id, AcquirerOperation.REFUND, 1),
                                40_000,
                                "INR",
                                "acq_r1",
                                Via.REQUEST)));

        awaitStatus(id, "PARTIALLY_REFUNDED");
        assertThat(sagaColumn(id, "status")).isEqualTo("COMPLETED"); // the saga wasn't involved
        assertThat(
                        get("/v1/refunds/" + r.body().path("id").asString(), m.testKey())
                                .body()
                                .path("status")
                                .asString())
                .isEqualTo("succeeded");
    }

    // --- helpers ---------------------------------------------------------------------------

    private String confirmedPayment(Merchant m) {
        Response r = createPayment(m.testKey(), with("confirm", true));
        assertThat(r.status()).as(r.raw().body()).isEqualTo(202);
        return r.body().path("id").asString();
    }

    private void publish(EventEnvelope reply) {
        publishRaw(reply.aggregateId(), CODEC.encode(reply));
    }

    private void publishRaw(String key, byte[] value) {
        try {
            kafka.send(SagaTopics.REPLIES.name(), key, value).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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

    private double counter(String name) {
        return meters.counter(name).count();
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

    private List<ConsumerRecord<String, byte[]>> deadLetters(String key) {
        Map<String, Object> config =
                Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                        broker.getBootstrapServers(),
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                        false,
                        ConsumerConfig.GROUP_ID_CONFIG,
                        "dlt-reader-" + UUID.randomUUID());
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(
                        config, new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions =
                    IntStream.range(0, SagaTopics.REPLIES_DLT.partitions())
                            .mapToObj(p -> new TopicPartition(SagaTopics.REPLIES_DLT.name(), p))
                            .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            List<ConsumerRecord<String, byte[]>> found = new java.util.ArrayList<>();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (found.isEmpty() && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200))
                        .forEach(r -> {
                            if (key.equals(r.key())) {
                                found.add(r);
                            }
                        });
            }
            return found;
        }
    }
}

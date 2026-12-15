package com.paystream.payment.infrastructure;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.Topics;
import com.paystream.events.payment.CancellationReason;
import com.paystream.events.payment.PaymentCancelledV1;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.payment.support.AbstractPaymentIT;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.kafka.EventRoundTrip;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.context.TestPropertySource;

/**
 * Phase 5 exit criterion "round-trip", broker half: payment events through a real Kafka with
 * payment-service's own configuration, and the topic it provisions (design §8).
 */
@Import(KafkaContainerConfig.class)
@TestPropertySource(properties = "paystream.kafka.provision-topics=true")
class EventRoundTripIT extends AbstractPaymentIT {

    @Autowired KafkaTemplate<String, byte[]> template;
    @Autowired ProducerFactory<String, byte[]> producers;
    @Autowired ConsumerFactory<String, byte[]> consumers;
    @Autowired KafkaAdmin admin;

    private EventRoundTrip roundTrip;

    @BeforeEach
    void setUp() {
        roundTrip = new EventRoundTrip(template, consumers, admin);
    }

    @Test
    void paymentServiceProvisionsItsTopicAsSpecified() throws Exception {
        roundTrip.assertProvisioned(Topics.PAYMENT_EVENTS);
    }

    @Test
    void producerAndConsumerUseTheContractedSettings() {
        EventRoundTrip.assertContractedSettings(producers, consumers);
    }

    @Test
    void everyReleasedPaymentSampleSurvivesTheBroker() throws Exception {
        roundTrip.assertReleasedSamplesSurvive(Topics.PAYMENT_EVENTS);
    }

    @Test
    void eventsOfOnePaymentArriveInOrder() throws Exception {
        String payment = PublicIds.newId(IdPrefix.PAYMENT);
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        Instant now = Instant.now();
        List<EventEnvelope> events =
                LongStream.range(0, 100)
                        .mapToObj(v ->
                                EventEnvelope.builder(
                                                new PaymentCancelledV1(
                                                        payment,
                                                        PaymentStatus.CANCELLED,
                                                        100 + v,
                                                        "INR",
                                                        CancellationReason.DUPLICATE,
                                                        now,
                                                        PaymentStatus.CREATED))
                                        .aggregateVersion(v)
                                        .merchantId(merchant)
                                        .livemode(false)
                                        .occurredAt(now)
                                        .producer("payment-service")
                                        .build())
                        .toList();

        roundTrip.assertOrderedPerKey(Topics.PAYMENT_EVENTS, events);
    }
}

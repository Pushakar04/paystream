package com.paystream.merchant.infrastructure;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.Topics;
import com.paystream.events.merchant.ApiKeyCreatedV1;
import com.paystream.events.merchant.ApiKeyRevokedV1;
import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.test.containers.KafkaContainerConfig;
import com.paystream.test.kafka.EventRoundTrip;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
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
 * Phase 5 exit criterion "round-trip", broker half: merchant events through a real Kafka with
 * merchant-service's own configuration, and the topic it provisions (design §8).
 */
@Import(KafkaContainerConfig.class)
@TestPropertySource(properties = "paystream.kafka.provision-topics=true")
class EventRoundTripIT extends AbstractIntegrationTest {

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
    void merchantServiceProvisionsItsTopicAsSpecified() throws Exception {
        roundTrip.assertProvisioned(Topics.MERCHANT_EVENTS);
    }

    @Test
    void producerAndConsumerUseTheContractedSettings() {
        EventRoundTrip.assertContractedSettings(producers, consumers);
    }

    @Test
    void everyReleasedMerchantSampleSurvivesTheBroker() throws Exception {
        roundTrip.assertReleasedSamplesSurvive(Topics.MERCHANT_EVENTS);
    }

    /**
     * The §2.7 case: different API keys of ONE merchant share the merchant key, so "created" and
     * "revoked" for that merchant can never be read in the wrong order.
     */
    @Test
    void keyEventsOfOneMerchantArriveInOrder() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        Instant now = Instant.now();
        List<EventEnvelope> events =
                IntStream.range(0, 50)
                        .boxed()
                        .flatMap(i -> {
                            String key = PublicIds.newId(IdPrefix.API_KEY);
                            String prefix = String.format("K%011d", i);
                            return java.util.stream.Stream.of(
                                    envelope(
                                            new ApiKeyCreatedV1(key, prefix, now),
                                            0,
                                            merchant,
                                            now),
                                    envelope(
                                            new ApiKeyRevokedV1(key, prefix, now),
                                            1,
                                            merchant,
                                            now));
                        })
                        .toList();

        roundTrip.assertOrderedPerKey(Topics.MERCHANT_EVENTS, events);
    }

    private static EventEnvelope envelope(
            com.paystream.events.EventPayload data, long version, String merchant, Instant now) {
        return EventEnvelope.builder(data)
                .aggregateVersion(version)
                .merchantId(merchant)
                .livemode(true)
                .occurredAt(now)
                .producer("merchant-service")
                .build();
    }
}

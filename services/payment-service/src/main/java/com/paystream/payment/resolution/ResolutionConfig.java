package com.paystream.payment.resolution;

import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import com.paystream.payment.refund.RefundProcessor;
import com.paystream.payment.saga.SagaConfig;
import com.paystream.payment.saga.SagaProperties;
import com.paystream.payment.saga.SagaService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;

/**
 * The resolution consumer (Phase 9d): its own group, {@code payment-service-resolutions}, so its
 * offsets, lag and inbox keys are separate from the reply consumer's, and a slow reconciliation
 * replay never delays live replies. Same failure policy as the reply consumer (P7-8).
 */
@Configuration(proxyBeanMethods = false)
public class ResolutionConfig {

    /** Read: produced and provisioned by reconciliation-service. */
    public static final TopicSpec EVENTS = Topics.RECONCILIATION_EVENTS;

    /** Owned: resolutions this service could not apply, {@code <topic>.<group>.dlt}. */
    public static final TopicSpec DLT =
            new TopicSpec(
                    EVENTS.name() + "." + SagaService.RESOLUTIONS_GROUP + ".dlt",
                    EVENTS.partitions(),
                    Duration.ofDays(30),
                    TopicSpec.CleanupPolicy.DELETE,
                    TopicSpec.KeyStrategy.AGGREGATE_ID);

    @Bean
    @ConditionalOnBooleanProperty("paystream.resolutions.consumer.enabled")
    ConcurrentMessageListenerContainer<String, byte[]> resolutionListener(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            EventCodec codec,
            SagaService sagas,
            RefundProcessor refunds,
            SagaProperties properties,
            MeterRegistry meters) {
        ContainerProperties container = new ContainerProperties(EVENTS.name());
        container.setGroupId(SagaService.RESOLUTIONS_GROUP);
        container.setAckMode(AckMode.RECORD);
        container.setMessageListener(new ResolutionListener(codec, sagas, refunds, meters));
        ConcurrentMessageListenerContainer<String, byte[]> listener =
                new ConcurrentMessageListenerContainer<>(SagaConfig.cast(consumers), container);
        listener.setConcurrency(properties.consumer().concurrency());
        listener.setCommonErrorHandler(
                SagaConfig.errorHandler(
                        dltProducer,
                        properties.consumer(),
                        meters,
                        DLT,
                        SagaService.RESOLUTIONS_GROUP));
        return listener;
    }
}

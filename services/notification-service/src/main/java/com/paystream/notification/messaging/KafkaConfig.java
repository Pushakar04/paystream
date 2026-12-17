package com.paystream.notification.messaging;

import com.paystream.common.error.TemporaryFailures;
import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.notification.event.FanOut;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * The payment-events consumer and the dead-letter topic (P10-1, P10-15: no retry topics).
 *
 * <p>Failure policy, as in ledger-service: a database that is down or busy is retried in place with
 * exponential backoff and no limit, blocking the partition (order kept); anything else goes to the
 * DLT at once. Webhook retries to merchants are a different thing: they live in the database
 * (ADR-011), not here.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ConsumerProperties.class, KafkaConfig.TopicProperties.class})
public class KafkaConfig {

    @ConfigurationProperties("paystream.kafka.topics")
    public record TopicProperties(Integer replicationFactor, Integer minInsyncReplicas) {}

    @Bean
    EventCodec eventCodec() {
        return new EventCodec();
    }

    @Bean
    @ConditionalOnBooleanProperty("paystream.webhooks.consumer.enabled")
    ConcurrentMessageListenerContainer<String, byte[]> paymentEventsListener(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            EventCodec codec,
            FanOut fanOut,
            ConsumerProperties properties,
            MeterRegistry meters) {
        ContainerProperties container = new ContainerProperties(NotificationTopics.SOURCE.name());
        container.setGroupId(NotificationTopics.GROUP);
        container.setAckMode(AckMode.RECORD); // commit each event once its deliveries committed
        container.setMessageListener(new PaymentEventsListener(codec, fanOut, meters));
        ConcurrentMessageListenerContainer<String, byte[]> listener =
                new ConcurrentMessageListenerContainer<>(cast(consumers), container);
        listener.setConcurrency(properties.concurrency());
        listener.setCommonErrorHandler(errorHandler(dltProducer, properties, meters));
        return listener;
    }

    static DefaultErrorHandler errorHandler(
            KafkaOperations<?, ?> dltProducer,
            ConsumerProperties properties,
            MeterRegistry meters) {
        DeadLetterPublishingRecoverer deadLetters =
                new DeadLetterPublishingRecoverer(
                        dltProducer,
                        (record, e) ->
                                new TopicPartition(
                                        NotificationTopics.DLT.name(), record.partition()));
        ExponentialBackOff backOff =
                new ExponentialBackOff(properties.retryInitial().toMillis(), 2.0);
        backOff.setMaxInterval(properties.retryMax().toMillis()); // no limit on attempts
        DefaultErrorHandler handler =
                new DefaultErrorHandler(
                        (record, e) -> {
                            deadLetters.accept(record, e); // throws if the DLT write fails
                            meters.counter(
                                            "paystream.consumer.dlt",
                                            "group",
                                            NotificationTopics.GROUP)
                                    .increment();
                        },
                        backOff);
        // Database trouble anywhere in the cause chain (lock wait, deadlock, optimistic lock, no
        // connection, a connection reset mid-transaction even when the rollback then fails too):
        // retried without limit. Anything else is a bad record: dead-lettered at once (P7-8,
        // Phase 11 F11-n).
        handler.setBackOffFunction(
                (record, e) -> TemporaryFailures.isTemporary(e) ? backOff : new FixedBackOff(0, 0));
        handler.setCommitRecovered(true);
        return handler;
    }

    @Bean
    @ConditionalOnBooleanProperty("paystream.kafka.provision-topics")
    NewTopic paymentEventsDeadLetterTopic(TopicProperties properties) {
        return newTopic(NotificationTopics.DLT, properties);
    }

    static NewTopic newTopic(TopicSpec spec, TopicProperties properties) {
        TopicBuilder builder =
                TopicBuilder.name(spec.name())
                        .partitions(spec.partitions())
                        .config(
                                TopicConfig.CLEANUP_POLICY_CONFIG,
                                spec.cleanupPolicy().configValue())
                        .config(TopicConfig.RETENTION_MS_CONFIG, spec.retentionMs());
        if (properties.replicationFactor() != null) {
            builder.replicas(properties.replicationFactor());
        }
        if (properties.minInsyncReplicas() != null) {
            builder.config(
                    TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG,
                    properties.minInsyncReplicas().toString());
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private static ConsumerFactory<String, byte[]> cast(ConsumerFactory<?, ?> factory) {
        return (ConsumerFactory<String, byte[]>) factory;
    }
}

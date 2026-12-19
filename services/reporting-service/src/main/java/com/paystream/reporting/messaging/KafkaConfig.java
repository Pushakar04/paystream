package com.paystream.reporting.messaging;

import com.paystream.common.error.TemporaryFailures;
import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.reporting.ReportingProperties;
import com.paystream.reporting.projection.EventApplier;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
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
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * The projection consumer and the topics this service owns.
 *
 * <p>Failure policy (P7-8, as in ledger-service): a database that is down or busy is retried in
 * place with exponential backoff and no limit, blocking the partition; anything else goes to the
 * source topic's dead-letter topic at once.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KafkaConfig.TopicProperties.class)
public class KafkaConfig {

    /**
     * @param replicationFactor {@code null} = the broker's {@code default.replication.factor}
     * @param minInsyncReplicas {@code null} = the broker's {@code min.insync.replicas}
     */
    @ConfigurationProperties("paystream.kafka.topics")
    public record TopicProperties(Integer replicationFactor, Integer minInsyncReplicas) {}

    @Bean
    @ConditionalOnBooleanProperty("paystream.reporting.consumer.enabled")
    ConcurrentMessageListenerContainer<String, byte[]> reportingListener(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            EventCodec codec,
            EventApplier applier,
            ProjectionMetrics metrics,
            ReportingProperties properties,
            MeterRegistry meters) {
        ContainerProperties container =
                new ContainerProperties(
                        ReportingTopics.SOURCES.stream()
                                .map(TopicSpec::name)
                                .toArray(String[]::new));
        container.setGroupId(properties.consumer().groupId());
        container.setAckMode(AckMode.RECORD);
        container.setMessageListener(new ReportingListener(codec, applier, metrics));
        ConcurrentMessageListenerContainer<String, byte[]> listener =
                new ConcurrentMessageListenerContainer<>(cast(consumers), container);
        listener.setConcurrency(properties.consumer().concurrency());
        listener.setCommonErrorHandler(errorHandler(dltProducer, properties.consumer(), meters));
        return listener;
    }

    static DefaultErrorHandler errorHandler(
            KafkaOperations<?, ?> dltProducer,
            ReportingProperties.Consumer properties,
            MeterRegistry meters) {
        String group = properties.groupId();
        DeadLetterPublishingRecoverer deadLetters =
                new DeadLetterPublishingRecoverer(
                        dltProducer,
                        (record, e) ->
                                new TopicPartition(
                                        record.topic() + "." + group + ".dlt", record.partition()));
        ExponentialBackOff backOff =
                new ExponentialBackOff(properties.retryInitial().toMillis(), 2.0);
        backOff.setMaxInterval(properties.retryMax().toMillis()); // no max elapsed time
        DefaultErrorHandler handler =
                new DefaultErrorHandler(
                        (record, e) -> {
                            deadLetters.accept(record, e); // throws if the DLT write fails
                            meters.counter("paystream.consumer.dlt", "group", group).increment();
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
    KafkaAdmin.NewTopics reportingTopics(
            TopicProperties properties, ReportingProperties reporting) {
        String group = reporting.consumer().groupId();
        List<NewTopic> topics = new ArrayList<>();
        ReportingTopics.SOURCES.forEach(
                s -> topics.add(newTopic(ReportingTopics.dlt(s, group), properties)));
        return new KafkaAdmin.NewTopics(topics.toArray(NewTopic[]::new));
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

    /** Boot's factory is configured with String/byte[] deserializers in application.yml. */
    @SuppressWarnings("unchecked")
    private static ConsumerFactory<String, byte[]> cast(ConsumerFactory<?, ?> factory) {
        return (ConsumerFactory<String, byte[]>) factory;
    }
}

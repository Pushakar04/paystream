package com.paystream.recon.messaging;

import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.recon.ReconProperties;
import com.paystream.recon.projection.ProjectionStore;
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
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.ExponentialBackOff;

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
    @ConditionalOnBooleanProperty("paystream.recon.consumer.enabled")
    ConcurrentMessageListenerContainer<String, byte[]> projectionListener(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            EventCodec codec,
            ProjectionStore store,
            ReconProperties properties,
            MeterRegistry meters) {
        ContainerProperties container =
                new ContainerProperties(
                        ReconTopics.SOURCES.stream().map(TopicSpec::name).toArray(String[]::new));
        container.setGroupId(ReconTopics.GROUP);
        container.setAckMode(AckMode.RECORD);
        container.setMessageListener(new ProjectionListener(codec, store, meters));
        ConcurrentMessageListenerContainer<String, byte[]> listener =
                new ConcurrentMessageListenerContainer<>(cast(consumers), container);
        listener.setConcurrency(properties.consumer().concurrency());
        listener.setCommonErrorHandler(errorHandler(dltProducer, properties.consumer(), meters));
        return listener;
    }

    static DefaultErrorHandler errorHandler(
            KafkaOperations<?, ?> dltProducer,
            ReconProperties.Consumer properties,
            MeterRegistry meters) {
        DeadLetterPublishingRecoverer deadLetters =
                new DeadLetterPublishingRecoverer(
                        dltProducer,
                        (record, e) ->
                                new TopicPartition(
                                        record.topic() + "." + ReconTopics.GROUP + ".dlt",
                                        record.partition()));
        ExponentialBackOff backOff =
                new ExponentialBackOff(properties.retryInitial().toMillis(), 2.0);
        backOff.setMaxInterval(properties.retryMax().toMillis()); // no max elapsed time
        DefaultErrorHandler handler =
                new DefaultErrorHandler(
                        (record, e) -> {
                            deadLetters.accept(record, e); // throws if the DLT write fails
                            meters.counter("paystream.consumer.dlt", "group", ReconTopics.GROUP)
                                    .increment();
                        },
                        backOff);
        handler.defaultFalse();
        handler.addRetryableExceptions(
                TransientDataAccessException.class, // lock wait timeout, deadlock
                DataAccessResourceFailureException.class, // cannot get a connection
                CannotCreateTransactionException.class); // MySQL down when the TX begins
        handler.setCommitRecovered(true);
        return handler;
    }

    @Bean
    @ConditionalOnBooleanProperty("paystream.kafka.provision-topics")
    KafkaAdmin.NewTopics reconTopics(TopicProperties properties) {
        List<NewTopic> topics = new ArrayList<>();
        topics.add(newTopic(ReconTopics.RECONCILIATION_EVENTS, properties));
        ReconTopics.SOURCES.forEach(s -> topics.add(newTopic(ReconTopics.dlt(s), properties)));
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

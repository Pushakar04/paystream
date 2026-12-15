package com.paystream.gateway.auth.revocation;

import com.paystream.events.EventCodec;
import com.paystream.events.TopicSpec;
import com.paystream.gateway.auth.ApiKeyAuthenticator;
import com.paystream.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.stream.IntStream;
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
import org.springframework.kafka.listener.CommonLoggingErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.ContainerProperties.AssignmentCommitOption;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.support.TopicPartitionOffset;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Revocation over Kafka (Phase 6, P6-6, P6-7): two listeners on {@code
 * paystream.merchant.events.v1}, one per cache tier.
 *
 * <table>
 *   <caption>The two listeners</caption>
 *   <tr><th></th><th>L2 cleaner</th><th>L1 broadcast</th></tr>
 *   <tr><td>Kafka mode</td><td>group {@code api-gateway}: one instance per message</td>
 *       <td>no group: every instance reads every message</td></tr>
 *   <tr><td>Starts at</td><td>its committed offset</td><td>the end of the log</td></tr>
 *   <tr><td>Commits</td><td>after the Redis delete</td><td>never</td></tr>
 *   <tr><td>Redis down</td><td>retries, backoff ≤ 5 s, forever</td><td>evicts L1 anyway</td></tr>
 *   <tr><td>Poison</td><td>dead-letter topic, then commit</td><td>logged, ignored</td></tr>
 * </table>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("paystream.gateway.revocation.enabled")
@EnableConfigurationProperties(KafkaRevocationConfig.TopicProperties.class)
public class KafkaRevocationConfig {

    /**
     * Same settings as the producing services (P5-8).
     *
     * @param replicationFactor {@code null} = the broker's {@code default.replication.factor}
     * @param minInsyncReplicas {@code null} = the broker's {@code min.insync.replicas}
     */
    @ConfigurationProperties("paystream.kafka.topics")
    public record TopicProperties(Integer replicationFactor, Integer minInsyncReplicas) {}

    @Bean
    RevocationEvents revocationEvents(MeterRegistry meters) {
        return new RevocationEvents(new EventCodec(), meters);
    }

    @Bean
    KafkaMessageListenerContainer<String, byte[]> revocationL2Cleaner(
            ConsumerFactory<?, ?> consumers,
            KafkaOperations<?, ?> dltProducer,
            RevocationEvents events,
            ApiKeyAuthenticator authenticator,
            GatewayProperties properties,
            MeterRegistry meters) {
        GatewayProperties.Revocation config = properties.revocation();
        ContainerProperties container = new ContainerProperties(RevocationTopics.SOURCE.name());
        container.setGroupId(RevocationTopics.GROUP);
        container.setAckMode(AckMode.RECORD); // commit each record once its delete succeeded
        container.setMessageListener(
                new RevocationL2Cleaner(events, authenticator, config.redisTimeout()));
        KafkaMessageListenerContainer<String, byte[]> listener =
                new KafkaMessageListenerContainer<>(cast(consumers), container);
        listener.setCommonErrorHandler(l2ErrorHandler(dltProducer, config, meters));
        return listener;
    }

    /**
     * Retry only a Redis outage, with exponential backoff and no limit: skipping a revocation would
     * leave a revoked key in L2 for up to 5 minutes, so the partition waits instead (and the lag
     * alert fires). Everything else, poison or a bug, goes to the dead-letter topic at once.
     */
    static DefaultErrorHandler l2ErrorHandler(
            KafkaOperations<?, ?> dltProducer,
            GatewayProperties.Revocation config,
            MeterRegistry meters) {
        DeadLetterPublishingRecoverer deadLetters =
                new DeadLetterPublishingRecoverer(
                        dltProducer,
                        (record, e) ->
                                new TopicPartition(
                                        RevocationTopics.DLT.name(), record.partition()));
        ExponentialBackOff backOff = new ExponentialBackOff(config.retryInitial().toMillis(), 2.0);
        backOff.setMaxInterval(
                config.retryMax().toMillis()); // no max elapsed time, no max attempts
        DefaultErrorHandler handler =
                new DefaultErrorHandler(
                        (record, e) -> {
                            deadLetters.accept(record, e); // throws if the DLT write fails
                            meters.counter(
                                            "paystream.consumer.dlt",
                                            "group",
                                            RevocationTopics.GROUP,
                                            "reason",
                                            reason(e))
                                    .increment();
                        },
                        backOff);
        handler.defaultFalse();
        handler.addRetryableExceptions(CacheUnavailableException.class);
        handler.setCommitRecovered(true);
        return handler;
    }

    @Bean
    KafkaMessageListenerContainer<String, byte[]> revocationBroadcast(
            ConsumerFactory<?, ?> consumers,
            RevocationEvents events,
            ApiKeyAuthenticator authenticator,
            GatewayProperties properties) {
        TopicSpec source = RevocationTopics.SOURCE;
        // Assigning every partition ourselves (no group.id) is what makes this a broadcast.
        TopicPartitionOffset[] all =
                IntStream.range(0, source.partitions())
                        .mapToObj(p ->
                                new TopicPartitionOffset(
                                        source.name(), p, TopicPartitionOffset.SeekPosition.END))
                        .toArray(TopicPartitionOffset[]::new);
        ContainerProperties container = new ContainerProperties(all);
        container.setAckMode(
                AckMode.MANUAL); // the listener never acknowledges: nothing is committed
        container.setAssignmentCommitOption(AssignmentCommitOption.NEVER);
        container.setMessageListener(
                new RevocationBroadcastListener(
                        events, authenticator, properties.revocation().redisTimeout()));
        KafkaMessageListenerContainer<String, byte[]> listener =
                new KafkaMessageListenerContainer<>(cast(consumers), container);
        listener.setCommonErrorHandler(new CommonLoggingErrorHandler());
        return listener;
    }

    /**
     * The dead-letter topic belongs to its consumer. Created locally; in AWS by IaC (P5-8), where
     * the gateway has no topic-create rights.
     */
    @Bean
    @ConditionalOnBooleanProperty("paystream.kafka.provision-topics")
    NewTopic revocationDeadLetterTopic(TopicProperties properties) {
        TopicSpec spec = RevocationTopics.DLT;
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

    private static String reason(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof PoisonEventException) {
                return "malformed";
            }
        }
        return "error";
    }

    /** Boot's factory is configured with String/byte[] deserializers in application.yml. */
    @SuppressWarnings("unchecked")
    private static ConsumerFactory<String, byte[]> cast(ConsumerFactory<?, ?> factory) {
        return (ConsumerFactory<String, byte[]>) factory;
    }
}

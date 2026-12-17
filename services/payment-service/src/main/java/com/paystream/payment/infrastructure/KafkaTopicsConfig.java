package com.paystream.payment.infrastructure;

import com.paystream.events.TopicSpec;
import com.paystream.events.Topics;
import com.paystream.payment.resolution.ResolutionConfig;
import com.paystream.payment.saga.SagaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Creates the topics this service is the only producer of (Phase 5, decision P5-8): payment events,
 * the saga's commands (Phase 7), and the dead letters of its reply and resolution (Phase 9d)
 * consumers. Spring's {@code KafkaAdmin} picks up {@link NewTopic} beans at startup and creates the
 * ones that don't exist; it never deletes a topic and (with {@code modify-topic-configs: false})
 * never changes an existing one.
 *
 * <p>Only when {@code paystream.kafka.provision-topics=true} (local). In AWS the same {@link
 * TopicSpec} is created by IaC and the application has no topic-create rights.
 *
 * <p>The same ~20 lines exist in each producing service. The outbox starter (Phase 6) will own
 * producer wiring and absorb this; a shared library for one bean would be premature (P5-9).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KafkaTopicsConfig.TopicProperties.class)
@ConditionalOnBooleanProperty("paystream.kafka.provision-topics")
public class KafkaTopicsConfig {

    /**
     * @param replicationFactor {@code null} = the broker's {@code default.replication.factor}
     * @param minInsyncReplicas {@code null} = the broker's {@code min.insync.replicas}
     */
    @ConfigurationProperties("paystream.kafka.topics")
    public record TopicProperties(Integer replicationFactor, Integer minInsyncReplicas) {}

    @Bean
    NewTopic paymentEventsTopic(TopicProperties properties) {
        return newTopic(Topics.PAYMENT_EVENTS, properties);
    }

    @Bean
    NewTopic authorizationCommandsTopic(TopicProperties properties) {
        return newTopic(SagaTopics.COMMANDS, properties);
    }

    @Bean
    NewTopic authorizationRepliesDeadLetterTopic(TopicProperties properties) {
        return newTopic(SagaTopics.REPLIES_DLT, properties);
    }

    @Bean
    NewTopic resolutionsDeadLetterTopic(TopicProperties properties) {
        return newTopic(ResolutionConfig.DLT, properties);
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
}

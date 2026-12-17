package com.paystream.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.paystream.events.Topics;
import java.time.Duration;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * Topic provisioning with this service's real {@code application.yml} (loaded by the config-data
 * initializer), without Docker: design §2.8 and §9.
 */
class KafkaTopicsConfigTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withInitializer(new ConfigDataApplicationContextInitializer())
                    .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
                    .withUserConfiguration(KafkaTopicsConfig.class)
                    // Port 1 is closed: the broker is "down".
                    .withPropertyValues("KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:1");

    @Test
    void aDownBrokerDoesNotStopTheServiceStartingAndDelaysItOnlyBriefly() {
        long start = System.nanoTime();
        runner.withPropertyValues("KAFKA_PROVISION_TOPICS=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(topics(context)).hasSize(4);
                });
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        // admin operation-timeout 5s + close-timeout 2s, plus slack for a slow CI machine.
        assertThat(took).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void provisioningIsOffUnlessEnabled() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(NewTopic.class);
            assertThat(context).hasSingleBean(KafkaAdmin.class);
        });
    }

    /**
     * Events, the saga's commands (Phase 7), and the dead letters of the reply consumer and of the
     * resolution consumer (Phase 9d).
     */
    @Test
    void theServiceProvisionsTheTopicsItProduces() {
        runner.withPropertyValues("KAFKA_PROVISION_TOPICS=true")
                .run(context ->
                        assertThat(topics(context))
                                .extracting(NewTopic::name, NewTopic::numPartitions)
                                .containsExactlyInAnyOrder(
                                        tuple(
                                                Topics.PAYMENT_EVENTS.name(),
                                                Topics.PAYMENT_EVENTS.partitions()),
                                        tuple(
                                                Topics.AUTHORIZATION_COMMANDS.name(),
                                                Topics.AUTHORIZATION_COMMANDS.partitions()),
                                        tuple(
                                                "paystream.authorization.replies.v1"
                                                        + ".payment-service-saga.dlt",
                                                Topics.AUTHORIZATION_REPLIES.partitions()),
                                        tuple(
                                                "paystream.reconciliation.events.v1"
                                                        + ".payment-service-resolutions.dlt",
                                                Topics.RECONCILIATION_EVENTS.partitions())));
    }

    @Test
    void replicationIsTheBrokerDefaultUnlessConfigured() {
        runner.withPropertyValues("KAFKA_PROVISION_TOPICS=true")
                .run(context -> {
                    NewTopic topic = context.getBean("paymentEventsTopic", NewTopic.class);
                    assertThat(topic.name()).isEqualTo(Topics.PAYMENT_EVENTS.name());
                    assertThat(topic.numPartitions()).isEqualTo(Topics.PAYMENT_EVENTS.partitions());
                    assertThat(topic.replicationFactor()).isEqualTo((short) -1);
                    assertThat(topic.configs())
                            .containsEntry("cleanup.policy", "delete")
                            .containsEntry("retention.ms", "604800000")
                            .doesNotContainKey("min.insync.replicas");
                });
    }

    @Test
    void explicitReplicationSettingsAreApplied() {
        runner.withPropertyValues(
                        "KAFKA_PROVISION_TOPICS=true",
                        "KAFKA_TOPIC_REPLICATION_FACTOR=3",
                        "KAFKA_TOPIC_MIN_INSYNC_REPLICAS=2")
                .run(context ->
                        assertThat(topics(context))
                                .allSatisfy(topic -> {
                                    assertThat(topic.replicationFactor()).isEqualTo((short) 3);
                                    assertThat(topic.configs())
                                            .containsEntry("min.insync.replicas", "2");
                                }));
    }

    private static java.util.Collection<NewTopic> topics(
            org.springframework.context.ApplicationContext context) {
        return context.getBeansOfType(NewTopic.class).values();
    }
}

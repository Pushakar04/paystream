package com.paystream.merchant.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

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
                    assertThat(context).hasSingleBean(NewTopic.class);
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

    @Test
    void replicationIsTheBrokerDefaultUnlessConfigured() {
        runner.withPropertyValues("KAFKA_PROVISION_TOPICS=true")
                .run(context -> {
                    NewTopic topic = context.getBean(NewTopic.class);
                    assertThat(topic.name()).isEqualTo(Topics.MERCHANT_EVENTS.name());
                    assertThat(topic.numPartitions())
                            .isEqualTo(Topics.MERCHANT_EVENTS.partitions());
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
                .run(context -> {
                    NewTopic topic = context.getBean(NewTopic.class);
                    assertThat(topic.replicationFactor()).isEqualTo((short) 3);
                    assertThat(topic.configs()).containsEntry("min.insync.replicas", "2");
                });
    }
}

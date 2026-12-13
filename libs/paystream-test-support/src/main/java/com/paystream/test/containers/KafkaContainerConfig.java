package com.paystream.test.containers;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Single-node Apache Kafka (KRaft) for integration tests. First used in Phase 5.
 *
 * <p>Single broker means replication factor 1: fine for testing application logic, NOT for testing
 * broker-failure behaviour. Those tests (Phase 14) run against the 3-broker Compose cluster.
 */
@TestConfiguration(proxyBeanMethods = false)
public class KafkaContainerConfig {

    @Bean
    @ServiceConnection
    public KafkaContainer kafkaContainer() {
        return new KafkaContainer(ContainerImages.KAFKA);
    }
}

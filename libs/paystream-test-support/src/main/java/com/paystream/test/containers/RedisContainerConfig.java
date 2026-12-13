package com.paystream.test.containers;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;

/**
 * Redis for integration tests. First used in Phase 2 (rate limiting, key cache) and Phase 4
 * (idempotency).
 *
 * <p>{@code name = "redis"} tells Spring Boot which connection details to derive from this generic
 * container (host + mapped port 6379).
 */
@TestConfiguration(proxyBeanMethods = false)
public class RedisContainerConfig {

    @Bean
    @ServiceConnection(name = "redis")
    public GenericContainer<?> redisContainer() {
        return new GenericContainer<>(ContainerImages.REDIS).withExposedPorts(6379);
    }
}

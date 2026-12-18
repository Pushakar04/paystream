package com.paystream.test.containers;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Starts a real MySQL for integration tests: {@code @Import(MySqlContainerConfig.class)}.
 *
 * <p>{@code @ServiceConnection} makes Spring Boot point the DataSource (and Flyway) at the
 * container automatically: no {@code @DynamicPropertySource} boilerplate.
 *
 * <p>Container lifecycle: the container is a Spring bean, so it lives as long as the cached test
 * application context. All test classes that share the same context configuration reuse one
 * container, which keeps the suite fast.
 *
 * <p>The server flags mirror the Compose configuration, especially {@code READ-COMMITTED} isolation
 * (ADR-0012). Tests running under a different isolation level than production can hide locking
 * bugs.
 *
 * <p>The connection reads and writes times in UTC, exactly as every service's {@code
 * spring.datasource.url} does ({@code
 * connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true}). Without it the driver converts
 * with the JVM's zone, so a test that passes in UTC (CI) fails on a laptop in another zone, and
 * production's own setting is never what the tests exercised.
 */
@TestConfiguration(proxyBeanMethods = false)
public class MySqlContainerConfig {

    @Bean
    @ServiceConnection
    public MySQLContainer mysqlContainer() {
        return new MySQLContainer(ContainerImages.MYSQL)
                .withDatabaseName("paystream_test")
                .withCommand(
                        "--transaction-isolation=READ-COMMITTED",
                        "--character-set-server=utf8mb4",
                        "--collation-server=utf8mb4_0900_ai_ci",
                        "--default-time-zone=+00:00")
                .withUrlParam("connectionTimeZone", "UTC")
                .withUrlParam("forceConnectionTimeZoneToSession", "true");
    }
}

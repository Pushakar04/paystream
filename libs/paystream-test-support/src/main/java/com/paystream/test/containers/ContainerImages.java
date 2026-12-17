package com.paystream.test.containers;

import org.testcontainers.utility.DockerImageName;

/**
 * Single source of truth for infrastructure image versions used in tests.
 *
 * <p>Keep these identical to {@code deploy/docker-compose/compose.yml}. A test that passes against
 * a different MySQL or Kafka version than production proves less than it appears to.
 */
public final class ContainerImages {

    public static final DockerImageName MYSQL = DockerImageName.parse("mysql:8.4.7");
    public static final DockerImageName KAFKA = DockerImageName.parse("apache/kafka:4.3.2");
    public static final DockerImageName REDIS = DockerImageName.parse("redis:7.4.7-alpine");

    /**
     * Fault injection (Phase 11): a TCP proxy whose faults (latency, refused connections, resets)
     * tests switch on and off. Test-only: it is not part of any deployment.
     */
    public static final DockerImageName TOXIPROXY =
            DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.12.0");

    private ContainerImages() {}
}

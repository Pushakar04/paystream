package com.paystream.events;

import java.time.Duration;
import java.util.Objects;

/**
 * Everything about a topic that is part of the contract. Replication factor and {@code
 * min.insync.replicas} are not here: they depend on the cluster (1 broker locally, 3 in the full
 * profile) and come from each service's configuration (decision P5-8).
 *
 * @param partitions fixed up front: adding partitions to a keyed topic moves keys between
 *     partitions and breaks per-key ordering at that moment (§2.7)
 */
public record TopicSpec(
        String name,
        int partitions,
        Duration retention,
        CleanupPolicy cleanupPolicy,
        KeyStrategy keyStrategy) {

    public enum CleanupPolicy {
        /** Keep every message until it is older than the retention. */
        DELETE("delete");

        private final String configValue;

        CleanupPolicy(String configValue) {
            this.configValue = configValue;
        }

        /** The value of Kafka's {@code cleanup.policy} topic config. */
        public String configValue() {
            return configValue;
        }
    }

    /** Which envelope field becomes the Kafka record key. Same key → same partition → ordered. */
    public enum KeyStrategy {
        AGGREGATE_ID,
        MERCHANT_ID
    }

    public TopicSpec {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(retention, "retention");
        Objects.requireNonNull(cleanupPolicy, "cleanupPolicy");
        Objects.requireNonNull(keyStrategy, "keyStrategy");
        if (partitions < 1) {
            throw new IllegalArgumentException("partitions must be positive");
        }
    }

    public String keyFor(EventEnvelope envelope) {
        if (envelope.type().topic() != this) {
            throw new IllegalArgumentException(envelope.type() + " is not published on " + name);
        }
        return switch (keyStrategy) {
            case AGGREGATE_ID -> envelope.aggregateId();
            case MERCHANT_ID -> envelope.merchantId();
        };
    }

    /** Kafka's {@code retention.ms} topic config. */
    public String retentionMs() {
        return Long.toString(retention.toMillis());
    }
}

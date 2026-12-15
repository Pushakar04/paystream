package com.paystream.outbox;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code paystream.outbox.*} (Phase 6 design §5.1).
 *
 * @param enabled runs the relay, lease and purge on this instance. The {@link OutboxWriter} works
 *     either way: events are still written, just not sent from here (chaos tests use this)
 * @param pollInterval sleep when there is nothing to publish
 * @param batchSize rows read per round; also bounds the duplicate burst after a crash
 * @param leaseTtl how long a leader keeps the lease without renewing
 * @param leaseAttemptInterval how often every instance tries to take or renew the lease
 * @param minBackoff first wait after a failed round
 * @param maxBackoff cap of the exponential backoff (Kafka down)
 * @param retention published rows are deleted after this long
 * @param purgeBatchSize rows per purge {@code DELETE}
 * @param purgeMaxBatchesPerRun bounds one purge run
 * @param purgeInterval how often the leader purges
 * @param statsInterval how often the leader refreshes the pending gauges
 * @param instanceId lease owner name; defaults to host name plus a random suffix
 * @param producer extra Kafka producer settings for the relay (e.g. shorter timeouts in tests).
 *     {@code acks} and idempotence cannot be weakened (see {@link KafkaOutboxSender})
 */
@ConfigurationProperties("paystream.outbox")
public record OutboxProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("100ms") Duration pollInterval,
        @DefaultValue("200") int batchSize,
        @DefaultValue("10s") Duration leaseTtl,
        @DefaultValue("3s") Duration leaseAttemptInterval,
        @DefaultValue("200ms") Duration minBackoff,
        @DefaultValue("5s") Duration maxBackoff,
        @DefaultValue("7d") Duration retention,
        @DefaultValue("1000") int purgeBatchSize,
        @DefaultValue("100") int purgeMaxBatchesPerRun,
        @DefaultValue("1h") Duration purgeInterval,
        @DefaultValue("5s") Duration statsInterval,
        String instanceId,
        Map<String, String> producer) {

    public OutboxProperties {
        requirePositive(pollInterval, "poll-interval");
        requirePositive(leaseTtl, "lease-ttl");
        requirePositive(leaseAttemptInterval, "lease-attempt-interval");
        requirePositive(minBackoff, "min-backoff");
        requirePositive(maxBackoff, "max-backoff");
        requirePositive(retention, "retention");
        requirePositive(purgeInterval, "purge-interval");
        requirePositive(statsInterval, "stats-interval");
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalStateException("paystream.outbox.batch-size must be 1..1000");
        }
        if (purgeBatchSize < 1 || purgeMaxBatchesPerRun < 1) {
            throw new IllegalStateException("paystream.outbox purge sizes must be positive");
        }
        // A leader must be able to miss one renewal without losing the lease.
        if (leaseAttemptInterval.multipliedBy(2).compareTo(leaseTtl) >= 0) {
            throw new IllegalStateException(
                    "paystream.outbox.lease-attempt-interval must be less than half of lease-ttl");
        }
        if (minBackoff.compareTo(maxBackoff) > 0) {
            throw new IllegalStateException("paystream.outbox.min-backoff exceeds max-backoff");
        }
        if (instanceId == null || instanceId.isBlank()) {
            instanceId = defaultInstanceId();
        }
        if (instanceId.length() > 100) {
            throw new IllegalStateException("paystream.outbox.instance-id is longer than 100");
        }
        producer = producer == null ? Map.of() : Map.copyOf(producer);
    }

    /** All defaults, with the given owner name. For tests and hand-built relays. */
    public static OutboxProperties defaults(String instanceId) {
        return new OutboxProperties(
                true,
                Duration.ofMillis(100),
                200,
                Duration.ofSeconds(10),
                Duration.ofSeconds(3),
                Duration.ofMillis(200),
                Duration.ofSeconds(5),
                Duration.ofDays(7),
                1000,
                100,
                Duration.ofHours(1),
                Duration.ofSeconds(5),
                instanceId,
                Map.of());
    }

    private static void requirePositive(Duration d, String name) {
        if (d == null || d.isNegative() || d.isZero()) {
            throw new IllegalStateException("paystream.outbox." + name + " must be positive");
        }
    }

    private static String defaultInstanceId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        if (host.length() > 80) {
            host = host.substring(0, 80);
        }
        return host + "-" + suffix;
    }
}

package com.paystream.payment.idempotency;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param retention how long MySQL remembers a key (blueprint §7.1: 7 days). After that the same key
 *     is treated as new.
 * @param leaseTtl how long a Redis {@code IN_PROGRESS} lease lives. A request that crashes frees
 *     its key after this; a request that runs longer may see a duplicate start, which MySQL then
 *     stops.
 * @param completedTtl how long Redis remembers a completed key (24 h). Only a shortcut: MySQL keeps
 *     the record for {@code retention}.
 */
@ConfigurationProperties("paystream.idempotency")
public record IdempotencyProperties(
        @DefaultValue("7d") Duration retention,
        @DefaultValue("60s") Duration leaseTtl,
        @DefaultValue("24h") Duration completedTtl,
        @DefaultValue Purge purge) {

    public IdempotencyProperties {
        requirePositive(retention, "retention");
        requirePositive(leaseTtl, "lease-ttl");
        requirePositive(completedTtl, "completed-ttl");
        if (completedTtl.compareTo(retention) > 0) {
            // Redis saying COMPLETED for a key MySQL has purged would replay nothing.
            throw new IllegalArgumentException(
                    "paystream.idempotency.completed-ttl must not exceed retention");
        }
    }

    /** Hourly deletion of expired records, in short batches (design §4). */
    public record Purge(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1h") Duration interval,
            @DefaultValue("1000") int batchSize,
            @DefaultValue("50") int maxBatchesPerRun) {

        public Purge {
            requirePositive(interval, "purge.interval");
            if (batchSize < 1 || maxBatchesPerRun < 1) {
                throw new IllegalArgumentException(
                        "paystream.idempotency.purge batch-size and max-batches-per-run must be"
                                + " positive");
            }
        }
    }

    private static void requirePositive(Duration d, String name) {
        if (d == null || d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(
                    "paystream.idempotency." + name + " must be positive");
        }
    }
}

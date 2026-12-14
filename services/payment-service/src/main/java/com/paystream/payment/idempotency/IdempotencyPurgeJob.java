package com.paystream.payment.idempotency;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes idempotency records past their retention (design §4), in batches of {@code batch-size}
 * with at most {@code max-batches-per-run} per run, so a backlog is worked off over several runs
 * instead of in one long statement.
 *
 * <p>Safe with several instances: deleting an already-deleted row is a no-op, and each batch is its
 * own short statement. After deletion the key counts as new (documented retention).
 */
@Component
@ConditionalOnBooleanProperty(name = "paystream.idempotency.purge.enabled", matchIfMissing = true)
public class IdempotencyPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyPurgeJob.class);

    private final IdempotencyRecordStore records;
    private final IdempotencyProperties properties;
    private final Clock clock;
    private final MeterRegistry meters;

    public IdempotencyPurgeJob(
            IdempotencyRecordStore records,
            IdempotencyProperties properties,
            Clock clock,
            MeterRegistry meters) {
        this.records = records;
        this.properties = properties;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(
            initialDelayString = "${paystream.idempotency.purge.interval:1h}",
            fixedDelayString = "${paystream.idempotency.purge.interval:1h}")
    void scheduled() {
        try {
            purge(clock.instant());
        } catch (RuntimeException e) {
            log.warn("Idempotency purge failed; the next run retries", e);
        }
    }

    /** Returns how many records were deleted. */
    public int purge(Instant now) {
        IdempotencyProperties.Purge p = properties.purge();
        int total = 0;
        for (int batch = 0; batch < p.maxBatchesPerRun(); batch++) {
            int deleted = records.deleteExpired(now, p.batchSize());
            total += deleted;
            if (deleted < p.batchSize()) {
                break;
            }
        }
        meters.counter("paystream.idempotency.purged").increment(total);
        if (total > 0) {
            log.info("Purged {} expired idempotency records", total);
        }
        return total;
    }
}

package com.paystream.outbox;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes published rows older than the retention (7 days, the topic's retention: design §2.6).
 * Leader only, in small batches, so it never holds many row locks at once. Pending rows are never
 * deleted, whatever their age.
 */
public class OutboxPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxPurgeJob.class);

    private final OutboxRepository repository;
    private final LeaseKeeper keeper;
    private final OutboxMetrics metrics;
    private final Duration retention;
    private final int batchSize;
    private final int maxBatches;

    public OutboxPurgeJob(
            OutboxRepository repository,
            LeaseKeeper keeper,
            OutboxMetrics metrics,
            OutboxProperties properties) {
        this.repository = repository;
        this.keeper = keeper;
        this.metrics = metrics;
        this.retention = properties.retention();
        this.batchSize = properties.purgeBatchSize();
        this.maxBatches = properties.purgeMaxBatchesPerRun();
    }

    /**
     * @return rows deleted by this run (0 on a non-leader)
     */
    public int purge() {
        if (!keeper.isLeader()) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < maxBatches; i++) {
            int deleted = repository.deletePublishedOlderThan(retention, batchSize);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        metrics.purged(total);
        if (total > 0) {
            log.info("Purged {} published outbox rows", total);
        }
        return total;
    }
}

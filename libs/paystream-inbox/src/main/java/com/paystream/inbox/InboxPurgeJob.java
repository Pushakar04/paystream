package com.paystream.inbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Deletes inbox records older than {@code paystream.inbox.retention}, in small batches so no
 * statement holds many locks.
 *
 * <p>Every instance runs it. That is safe without a leader: each run deletes only old rows, and two
 * runs deleting the same rows just find fewer. Ages use the database clock, like the outbox.
 */
public class InboxPurgeJob implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(InboxPurgeJob.class);

    private final JdbcTemplate jdbc;
    private final InboxProperties properties;
    private final Counter purged;
    private ScheduledExecutorService scheduler;

    public InboxPurgeJob(JdbcTemplate jdbc, InboxProperties properties, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.purged = meters.counter("paystream.inbox.purged");
    }

    /**
     * @return rows deleted by this run
     */
    public int purge() {
        int total = 0;
        for (int i = 0; i < properties.purgeMaxBatchesPerRun(); i++) {
            int deleted =
                    jdbc.update(
                            "DELETE FROM processed_events"
                                    + " WHERE processed_at < NOW(6) - INTERVAL ? MICROSECOND"
                                    + " ORDER BY processed_at LIMIT ?",
                            properties.retention().toNanos() / 1000,
                            properties.purgeBatchSize());
            total += deleted;
            if (deleted < properties.purgeBatchSize()) {
                break;
            }
        }
        purged.increment(total);
        if (total > 0) {
            log.info("Purged {} inbox records", total);
        }
        return total;
    }

    @Override
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "inbox-purge");
                    t.setDaemon(true);
                    return t;
                });
        long every = properties.purgeInterval().toMillis();
        scheduler.scheduleWithFixedDelay(this::purgeQuietly, every, every, TimeUnit.MILLISECONDS);
    }

    private void purgeQuietly() {
        try {
            purge();
        } catch (RuntimeException e) {
            // Next run tries again; an old record left a little longer is harmless.
            log.warn("Inbox purge failed: {}", e.toString());
        }
    }

    @Override
    public synchronized void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return scheduler != null;
    }
}

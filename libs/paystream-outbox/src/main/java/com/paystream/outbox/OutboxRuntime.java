package com.paystream.outbox;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Owns the outbox threads:
 *
 * <ul>
 *   <li>{@code outbox-relay}: the relay loop;
 *   <li>{@code outbox-lease}: lease attempts only, so a slow Kafka send or a purge never delays a
 *       renewal;
 *   <li>{@code outbox-maintenance}: pending gauges and the purge job.
 * </ul>
 *
 * <p>Started last and stopped first ({@link SmartLifecycle} default phase), so on shutdown the
 * relay stops before Kafka and the DataSource close. A graceful stop releases the lease at once:
 * the next leader takes over without waiting for the TTL.
 */
public class OutboxRuntime implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRuntime.class);

    private final OutboxRelay relay;
    private final LeaseKeeper keeper;
    private final OutboxPurgeJob purgeJob;
    private final OutboxMetrics metrics;
    private final OutboxRepository repository;
    private final OutboxProperties properties;
    private ScheduledExecutorService leaseThread;
    private ScheduledExecutorService maintenanceThread;
    private Thread relayThread;
    private volatile boolean running;

    public OutboxRuntime(
            OutboxRelay relay,
            LeaseKeeper keeper,
            OutboxPurgeJob purgeJob,
            OutboxMetrics metrics,
            OutboxRepository repository,
            OutboxProperties properties) {
        this.relay = relay;
        this.keeper = keeper;
        this.purgeJob = purgeJob;
        this.metrics = metrics;
        this.repository = repository;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        leaseThread = Executors.newSingleThreadScheduledExecutor(daemon("outbox-lease"));
        maintenanceThread =
                Executors.newSingleThreadScheduledExecutor(daemon("outbox-maintenance"));
        leaseThread.scheduleWithFixedDelay(
                guarded("lease", keeper::tick),
                0,
                millis(properties.leaseAttemptInterval()),
                TimeUnit.MILLISECONDS);
        maintenanceThread.scheduleWithFixedDelay(
                guarded("stats", () -> metrics.refresh(repository, keeper.isLeader())),
                millis(properties.statsInterval()),
                millis(properties.statsInterval()),
                TimeUnit.MILLISECONDS);
        maintenanceThread.scheduleWithFixedDelay(
                guarded("purge", purgeJob::purge),
                millis(properties.purgeInterval()),
                millis(properties.purgeInterval()),
                TimeUnit.MILLISECONDS);
        relayThread = Thread.ofPlatform().name("outbox-relay").daemon().start(relay::run);
        running = true;
        log.info("Outbox relay started as {}", keeper.owner());
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        relay.stop();
        relayThread.interrupt();
        try {
            relayThread.join(Duration.ofSeconds(10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        leaseThread.shutdownNow();
        maintenanceThread.shutdownNow();
        try {
            leaseThread.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        keeper.release();
        log.info("Outbox relay stopped ({})", keeper.owner());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static Runnable guarded(String name, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                // an exception would cancel all future runs of a scheduled task
                log.warn("Outbox {} task failed: {}", name, e.toString());
            }
        };
    }

    private static long millis(Duration d) {
        return Math.max(1, d.toMillis());
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return Thread.ofPlatform().name(name).daemon().factory();
    }
}

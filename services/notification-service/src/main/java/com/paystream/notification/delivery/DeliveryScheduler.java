package com.paystream.notification.delivery;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.config.WebhookProperties;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.notification.infrastructure.DeliveryStore.Claimed;
import com.paystream.notification.infrastructure.DeliveryStore.LostAttempt;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The claim loop (design §2.5). Each pass, in a <b>short</b> transaction:
 *
 * <ol>
 *   <li>expired leases (a worker that never reported back): the lost attempt is recorded as {@code
 *       lease_expired}; the delivery is claimed again, or DEAD if that was the last attempt;
 *   <li>due PENDING deliveries, oldest first, {@code FOR UPDATE SKIP LOCKED} so several instances
 *       claim disjoint rows without waiting for each other;
 * </ol>
 *
 * each set to IN_FLIGHT with a lease and one more attempt. The transaction commits (row locks
 * released) before any HTTP call; the POSTs run on virtual threads. Also disables endpoints that
 * have failed for {@code disable-after} (§2.9).
 */
public class DeliveryScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DeliveryScheduler.class);

    private final DeliveryStore store;
    private final DeliveryWorker worker;
    private final HostLimiter limiter;
    private final RetrySchedule schedule;
    private final DeliveryWake wake;
    private final TransactionTemplate tx;
    private final WebhookProperties props;
    private final MeterRegistry meters;
    private final Clock clock;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Phaser inFlight = new Phaser(1);
    private volatile Thread loop;
    private volatile boolean running;

    public DeliveryScheduler(
            DeliveryStore store,
            DeliveryWorker worker,
            HostLimiter limiter,
            RetrySchedule schedule,
            DeliveryWake wake,
            TransactionTemplate tx,
            WebhookProperties props,
            MeterRegistry meters,
            Clock clock) {
        this.store = store;
        this.worker = worker;
        this.limiter = limiter;
        this.schedule = schedule;
        this.wake = wake;
        this.tx = tx;
        this.props = props;
        this.meters = meters;
        this.clock = clock;
    }

    /** One pass: auto-disable, claim, hand the claims to workers. Returns the number claimed. */
    public int runOnce() {
        Instant now = clock.instant();
        disableFailing(now);
        List<Claimed> claims = claim(now);
        for (Claimed c : claims) {
            inFlight.register();
            workers.submit(() -> {
                try {
                    worker.deliver(c);
                } catch (RuntimeException e) {
                    // The lease brings the row back; nothing else to do here.
                    log.error("Webhook delivery attempt failed unexpectedly", e);
                } finally {
                    inFlight.arriveAndDeregister();
                }
            });
        }
        return claims.size();
    }

    /** Tests: waits until every worker started so far has finished. */
    public void awaitIdle(Duration max) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        while (inFlight.getRegisteredParties() > 1) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("workers still running after " + max);
            }
            TimeUnit.MILLISECONDS.sleep(5);
        }
    }

    List<Claimed> claim(Instant now) {
        int room = Math.min(props.scheduler().batch(), limiter.available());
        if (room <= 0) {
            return List.of();
        }
        Duration lease = props.scheduler().lease();
        List<Claimed> claimed =
                tx.execute(s -> {
                    List<Claimed> out = new ArrayList<>();
                    for (LostAttempt lost : store.lockExpiredLeases(now, room)) {
                        store.recordLost(lost, lease);
                        meters.counter("paystream.webhooks.leases_expired").increment();
                        // A redelivery whose result was lost is sent again: it is the one attempt
                        // the merchant asked for, and it never got an answer.
                        if (!lost.redelivery() && lost.attempt() >= schedule.maxAttempts()) {
                            store.dead(lost.deliveryId(), "schedule_exhausted", now);
                        } else {
                            Claimed again = new Claimed(lost.deliveryId(), lost.attempt() + 1);
                            store.lease(again, now, lease);
                            out.add(again);
                        }
                    }
                    for (Claimed due : store.lockDue(now, room - out.size())) {
                        store.lease(due, now, lease);
                        out.add(due);
                    }
                    return out;
                });
        return claimed == null ? List.of() : claimed;
    }

    private void disableFailing(Instant now) {
        List<UUID> disabled =
                tx.execute(s -> store.disableFailing(now.minus(props.disableAfter()), now));
        if (disabled == null) {
            return;
        }
        for (UUID id : disabled) {
            meters.counter("paystream.webhooks.endpoints.disabled", "reason", "failing")
                    .increment();
            // A real system would also email the merchant (design §2.9); we have no email.
            log.error(
                    "Webhook endpoint {} disabled: every attempt failed for {}",
                    PublicIds.encode(IdPrefix.WEBHOOK_ENDPOINT, id),
                    props.disableAfter());
        }
    }

    // --- lifecycle ---------------------------------------------------------------------------

    @Override
    public void start() {
        if (!props.scheduler().enabled()) {
            return;
        }
        running = true;
        loop =
                Thread.ofPlatform()
                        .name("webhook-scheduler")
                        .daemon()
                        .start(() -> {
                            while (running) {
                                try {
                                    runOnce();
                                } catch (RuntimeException e) {
                                    log.warn("Webhook scheduler pass failed", e);
                                }
                                try {
                                    wake.await(props.scheduler().interval());
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                            }
                        });
    }

    @Override
    public void stop() {
        running = false;
        Thread t = loop;
        if (t != null) {
            t.interrupt();
        }
        workers.shutdown();
        try {
            // In-flight POSTs finish or time out; an unfinished one comes back via its lease.
            workers.awaitTermination(
                    props.http().timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}

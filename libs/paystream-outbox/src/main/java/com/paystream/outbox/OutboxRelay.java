package com.paystream.outbox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Copies pending outbox rows to Kafka, at least once, in id order (design §2.4).
 *
 * <ol>
 *   <li>Read a batch of pending rows. No lock, no transaction held.
 *   <li>Send them all asynchronously, then wait for the acknowledgements in id order.
 *   <li>Mark only the <b>successful prefix</b>: everything up to the first failure. The failed row
 *       and everything after it are sent again next round. Consumers may see a duplicate, never a
 *       later version of an aggregate before an earlier one.
 * </ol>
 *
 * <p>Only the lease holder relays, and its writes are fenced (§2.5).
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    public enum Outcome {
        NOT_LEADER,
        IDLE,
        PUBLISHED,
        FAILED,
        LEASE_LOST
    }

    /**
     * @param read rows read this round
     * @param published rows marked as published
     */
    public record BatchResult(Outcome outcome, int read, int published) {}

    private final OutboxRepository repository;
    private final OutboxSender sender;
    private final LeaseKeeper keeper;
    private final OutboxMetrics metrics;
    private final int batchSize;
    private final Duration sendTimeout;
    private final Duration pollInterval;
    private final Backoff backoff;
    private volatile boolean running;

    public OutboxRelay(
            OutboxRepository repository,
            OutboxSender sender,
            LeaseKeeper keeper,
            OutboxMetrics metrics,
            OutboxProperties properties,
            Duration sendTimeout) {
        this.repository = repository;
        this.sender = sender;
        this.keeper = keeper;
        this.metrics = metrics;
        this.batchSize = properties.batchSize();
        this.sendTimeout = sendTimeout;
        this.pollInterval = properties.pollInterval();
        this.backoff = new Backoff(properties.minBackoff(), properties.maxBackoff());
    }

    /** One round. Public so tests (and the chaos runbook) can drive the relay step by step. */
    public BatchResult publishOnce() {
        Optional<Fence> fence = keeper.fence();
        if (fence.isEmpty()) {
            return new BatchResult(Outcome.NOT_LEADER, 0, 0);
        }
        List<OutboxRow> rows = repository.findPending(batchSize);
        if (rows.isEmpty()) {
            return new BatchResult(Outcome.IDLE, 0, 0);
        }

        List<CompletableFuture<?>> acks = new ArrayList<>(rows.size());
        Throwable failure = null;
        for (OutboxRow row : rows) {
            try {
                acks.add(sender.send(row));
            } catch (RuntimeException e) {
                failure = e; // rows after this one aren't even sent: they couldn't be marked
                break;
            }
        }
        int ok = 0;
        long deadline = System.nanoTime() + sendTimeout.toNanos();
        for (CompletableFuture<?> ack : acks) {
            try {
                ack.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                ok++;
            } catch (ExecutionException e) {
                failure = e.getCause() == null ? e : e.getCause();
                break;
            } catch (TimeoutException e) {
                failure = e;
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failure = e;
                break;
            }
        }

        List<OutboxRow> sent = rows.subList(0, ok);
        OptionalInt marked =
                repository.markPublished(sent.stream().map(OutboxRow::id).toList(), fence.get());
        if (marked.isEmpty()) {
            keeper.lost();
            metrics.fenced();
            return new BatchResult(Outcome.LEASE_LOST, rows.size(), 0);
        }
        countByTopic(sent);
        if (failure == null) {
            return new BatchResult(Outcome.PUBLISHED, rows.size(), marked.getAsInt());
        }
        OutboxRow blocked = rows.get(ok);
        metrics.failure(blocked.topic(), failure);
        log.warn(
                "Outbox publish failed at row {} ({}, attempt {}): {}",
                blocked.id(),
                blocked.eventType(),
                blocked.publishAttempts() + 1,
                failure.toString());
        if (repository.recordFailure(blocked.id(), failure.toString(), fence.get()).isEmpty()) {
            keeper.lost();
            metrics.fenced();
            return new BatchResult(Outcome.LEASE_LOST, rows.size(), marked.getAsInt());
        }
        return new BatchResult(Outcome.FAILED, rows.size(), marked.getAsInt());
    }

    /** The relay thread's body: rounds until {@link #stop()}. */
    public void run() {
        running = true;
        while (running && !Thread.currentThread().isInterrupted()) {
            Duration pause;
            try {
                pause = pauseAfter(publishOnce());
            } catch (RuntimeException e) {
                // database down, or a bug: never let the thread die
                log.warn("Outbox relay round failed: {}", e.toString());
                pause = backoff.next();
            }
            if (!pause.isZero()) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public void stop() {
        running = false;
    }

    /** How long to wait before the next round. A full batch means more is waiting: go again now. */
    Duration pauseAfter(BatchResult result) {
        return switch (result.outcome()) {
            case FAILED -> backoff.next();
            case PUBLISHED -> {
                backoff.reset();
                yield result.read() >= batchSize ? Duration.ZERO : pollInterval;
            }
            case IDLE -> {
                backoff.reset();
                yield pollInterval;
            }
            case NOT_LEADER, LEASE_LOST -> pollInterval;
        };
    }

    private void countByTopic(List<OutboxRow> sent) {
        Map<String, Integer> perTopic = new LinkedHashMap<>();
        sent.forEach(r -> perTopic.merge(r.topic(), 1, Integer::sum));
        perTopic.forEach(metrics::published);
    }
}

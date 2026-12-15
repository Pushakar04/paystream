package com.paystream.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Outbox meters (design §2.12). The pending gauges are computed by the leader only, so N instances
 * don't all count the same table. On other instances they read NaN ("not measured here"), which
 * never trips a "greater than" alert.
 */
public class OutboxMetrics {

    private final MeterRegistry registry;
    private final AtomicReference<PendingStats> stats = new AtomicReference<>(PendingStats.UNKNOWN);

    public OutboxMetrics(MeterRegistry registry, LeaseKeeper keeper) {
        this.registry = registry;
        Gauge.builder("paystream.outbox.pending", stats, s -> nanIfUnknown(s.get().pending()))
                .description("Unpublished outbox rows (leader only)")
                .register(registry);
        Gauge.builder("paystream.outbox.oldest.pending.age", stats, s -> s.get().oldestAgeSeconds())
                .baseUnit("seconds")
                .description("Age of the oldest unpublished row (leader only)")
                .register(registry);
        Gauge.builder(
                        "paystream.outbox.max.attempts",
                        stats,
                        s -> nanIfUnknown(s.get().maxAttempts()))
                .description("Highest publish_attempts among pending rows: a poison row shows here")
                .register(registry);
        Gauge.builder("paystream.outbox.relay.leader", keeper, k -> k.isLeader() ? 1 : 0)
                .description("1 on the instance currently relaying")
                .register(registry);
    }

    void refresh(OutboxRepository repository, boolean leader) {
        stats.set(leader ? repository.pendingStats() : PendingStats.UNKNOWN);
    }

    void published(String topic, int count) {
        Counter.builder("paystream.outbox.published")
                .tag("topic", topic)
                .register(registry)
                .increment(count);
    }

    void failure(String topic, Throwable cause) {
        Counter.builder("paystream.outbox.publish.failures")
                .tag("topic", topic)
                .tag("reason", cause.getClass().getSimpleName())
                .register(registry)
                .increment();
    }

    void fenced() {
        registry.counter("paystream.outbox.fenced").increment();
    }

    void purged(int count) {
        registry.counter("paystream.outbox.purged").increment(count);
    }

    private static double nanIfUnknown(long value) {
        return value < 0 ? Double.NaN : value;
    }
}

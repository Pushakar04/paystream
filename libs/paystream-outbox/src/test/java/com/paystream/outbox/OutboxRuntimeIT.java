package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.paystream.events.EventEnvelope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Two service instances, each with the full runtime (lease thread, relay thread, maintenance):
 * exactly one relays, and when it stops the other takes over without losing an event (§6.2).
 */
class OutboxRuntimeIT extends AbstractOutboxIT {

    private record Instance(OutboxRuntime runtime, LeaseKeeper keeper) {}

    private Instance instance(String owner) {
        OutboxProperties props =
                new OutboxProperties(
                        true,
                        Duration.ofMillis(50),
                        50,
                        Duration.ofSeconds(2),
                        Duration.ofMillis(300),
                        Duration.ofMillis(100),
                        Duration.ofSeconds(1),
                        Duration.ofDays(7),
                        1000,
                        10,
                        Duration.ofHours(1),
                        Duration.ofSeconds(1),
                        owner,
                        Map.of());
        KafkaOutboxSender sender = sender(Map.of());
        LeaseKeeper keeper = new LeaseKeeper(new RelayLease(dataSource), owner, props.leaseTtl());
        OutboxMetrics metrics = new OutboxMetrics(new SimpleMeterRegistry(), keeper);
        OutboxRelay relay =
                new OutboxRelay(repository, sender, keeper, metrics, props, sender.sendTimeout());
        OutboxRuntime runtime =
                new OutboxRuntime(
                        relay,
                        keeper,
                        new OutboxPurgeJob(repository, keeper, metrics, props),
                        metrics,
                        repository,
                        props);
        toClose.add(runtime::stop); // closed before its sender (reverse order)
        return new Instance(runtime, keeper);
    }

    @Test
    @Tag("fault") // F11-m: a graceful stop hands the lease over at once (Phase 11)
    void oneLeaderRelaysAndTheOtherTakesOverWhenItStops() {
        Instance a = instance("instance-a");
        Instance b = instance("instance-b");
        a.runtime().start();
        b.runtime().start();

        await().atMost(Duration.ofSeconds(5))
                .until(() -> a.keeper().isLeader() || b.keeper().isLeader());
        assertThat(a.keeper().isLeader() && b.keeper().isLeader()).isFalse();
        Instance leader = a.keeper().isLeader() ? a : b;
        Instance standby = leader == a ? b : a;

        List<EventEnvelope> events = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            List<EventEnvelope> tx =
                    List.of(
                            TestEvents.paymentCreated("pay_x", 1),
                            TestEvents.paymentCreated("pay_x", 1));
            write(tx);
            events.addAll(tx);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> pending() == 0);

        leader.runtime().stop(); // graceful: releases the lease, no waiting for the 2 s TTL
        await().atMost(Duration.ofSeconds(1)).until(() -> standby.keeper().isLeader());

        for (int i = 0; i < 5; i++) {
            List<EventEnvelope> tx =
                    List.of(
                            TestEvents.paymentCreated("pay_x", 1),
                            TestEvents.paymentCreated("pay_x", 1));
            write(tx);
            events.addAll(tx);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> pending() == 0);

        Map<String, Long> copies =
                consume(
                                PAYMENT_TOPIC,
                                events.stream()
                                        .map(EventEnvelope::eventId)
                                        .collect(Collectors.toSet()),
                                r -> r.size() >= 20)
                        .stream()
                        .collect(Collectors.groupingBy(ConsumerRecord::key, Collectors.counting()));
        assertThat(copies).hasSize(20);
    }
}
